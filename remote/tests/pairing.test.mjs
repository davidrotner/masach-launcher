import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import {
  base64UrlEncode,
  beginBrowserPairing,
  buildPairingTranscript,
  createBrowserClaimant,
  readPairCodeFromHash,
  validatePairingCode,
} from '../assets/pairing.js';

function rawToDer(signature) {
  let r = signature.subarray(0, 32);
  let s = signature.subarray(32, 64);
  while (r.length > 1 && r[0] === 0) r = r.subarray(1);
  while (s.length > 1 && s[0] === 0) s = s.subarray(1);
  if (r[0] & 0x80) r = Buffer.concat([Buffer.from([0]), r]);
  if (s[0] & 0x80) s = Buffer.concat([Buffer.from([0]), s]);
  const body = Buffer.concat([
    Buffer.from([0x02, r.length]), r,
    Buffer.from([0x02, s.length]), s,
  ]);
  return Buffer.concat([Buffer.from([0x30, body.length]), body]);
}

function verifyProof(jwk, proof, transcript) {
  const key = crypto.createPublicKey({
    key: { kty: 'EC', crv: 'P-256', x: jwk.x, y: jwk.y },
    format: 'jwk',
  });
  const sig = Buffer.from(proof.signature, 'base64url');
  assert.equal(sig.length, 64);
  return crypto.verify('sha256', Buffer.from(transcript, 'utf8'), key, rawToDer(sig));
}

test('pairing code validation accepts exactly 8 digits', () => {
  assert.equal(validatePairingCode('48291357'), true);
  assert.equal(validatePairingCode('4829135'), false);
  assert.equal(validatePairingCode('482913578'), false);
  assert.equal(validatePairingCode('4829135a'), false);
  assert.equal(validatePairingCode(''), false);
  assert.equal(validatePairingCode(null), false);
});

test('canonical transcript has one line per field and no trailing newline', () => {
  const transcript = buildPairingTranscript({
    challengeId: 'challenge_synthetic_0002',
    nonce: 'synthetic-nonce-value-0000000000000000000000000',
    purpose: 'browser_claim',
    code: '48291357',
  });
  assert.equal(transcript, [
    'masach-pairing-claim-v1',
    'challenge_synthetic_0002',
    'synthetic-nonce-value-0000000000000000000000000',
    'browser_claim',
    '48291357',
  ].join('\n'));
  assert.equal(transcript.endsWith('\n'), false);
  assert.equal(base64UrlEncode(new Uint8Array([0xfb, 0xff])), '-_8');
});

test('ephemeral claimant creates P-256 public JWK only and verifies ES256 raw signature', async () => {
  const claimant = await createBrowserClaimant(crypto);
  assert.equal(claimant.publicKeyJwk.kty, 'EC');
  assert.equal(claimant.publicKeyJwk.crv, 'P-256');
  assert.equal(claimant.publicKeyJwk.d, undefined);
  assert.match(claimant.publicKeyJwk.x, /^[A-Za-z0-9_-]{43}$/);
  assert.match(claimant.publicKeyJwk.y, /^[A-Za-z0-9_-]{43}$/);
  const fields = {
    challengeId: 'challenge_synthetic_0002',
    nonce: 'c3ludGhldGljLW5vbmNlLW5vdC1yZWFsLTAwMDAwMDE',
    purpose: 'browser_claim',
    code: '48291357',
  };
  const proof = await claimant.prove(fields);
  assert.equal(proof.alg, 'ES256');
  assert.match(proof.signature, /^[A-Za-z0-9_-]{86}$/);
  assert.equal(verifyProof(claimant.publicKeyJwk, proof, buildPairingTranscript(fields)), true);
  assert.equal(verifyProof(claimant.publicKeyJwk, proof, buildPairingTranscript({ ...fields, code: '11112222' })), false);
});

test('beginBrowserPairing sends challenge then claim with proof, never calls approval paths', async () => {
  const calls = [];
  const fakeApi = {
    async createChallenge(purpose) {
      calls.push({ name: 'challenge', purpose });
      return {
        protocolVersion: '1.0',
        challengeId: 'challenge_synthetic_0002',
        nonce: 'c3ludGhldGljLW5vbmNlLW5vdC1yZWFsLTAwMDAwMDE',
        purpose,
        expiresAt: '2026-12-16T10:00:10Z',
      };
    },
    async claimPairing(body) {
      calls.push({ name: 'claim', body });
      return {
        protocolVersion: '1.0',
        claimId: 'claim_synthetic_browser_0001',
        pollSecret: 'c3ludGhldGljLXBvbGwtc2VjcmV0LW5vdC1yZWFsLTAwMDAwMDAwMDE',
        kind: 'browser',
        status: 'pending_physical_approval',
        verificationNumber: '307914',
        expiresAt: '2026-12-16T10:00:10Z',
      };
    },
  };
  const pending = await beginBrowserPairing(fakeApi, { code: '48291357', cryptoImpl: crypto });
  assert.equal(pending.status, 'pending_physical_approval');
  assert.equal(pending.verificationNumber, '307914');
  assert.equal(calls.length, 2);
  assert.deepEqual(calls[0], { name: 'challenge', purpose: 'browser_claim' });
  assert.equal(calls[1].name, 'claim');
  assert.equal(calls[1].body.kind, 'browser');
  assert.equal(calls[1].body.code, '48291357');
  assert.equal(calls[1].body.challengeId, 'challenge_synthetic_0002');
  assert.deepEqual(Object.keys(calls[1].body.clientPublicKey).sort(), ['crv', 'kty', 'x', 'y']);
  assert.equal(calls[1].body.proof.alg, 'ES256');
  assert.match(calls[1].body.proof.signature, /^[A-Za-z0-9_-]{86}$/);
  const transcript = buildPairingTranscript({
    challengeId: 'challenge_synthetic_0002',
    nonce: 'c3ludGhldGljLW5vbmNlLW5vdC1yZWFsLTAwMDAwMDE',
    purpose: 'browser_claim',
    code: '48291357',
  });
  assert.equal(verifyProof(calls[1].body.clientPublicKey, calls[1].body.proof, transcript), true);
});

test('invalid code fails before any network call and errors never echo the code', async () => {
  let called = false;
  const fakeApi = {
    createChallenge() { called = true; },
    claimPairing() { called = true; },
  };
  await assert.rejects(
    () => beginBrowserPairing(fakeApi, { code: '1234567', cryptoImpl: crypto }),
    (err) => {
      assert.equal(err.code, 'code_invalid');
      assert.equal(err.message.includes('1234567'), false);
      return true;
    },
  );
  assert.equal(called, false);
});

test('malformed challenge response and unsupported crypto are rejected', async () => {
  const badApi = {
    async createChallenge() { return { protocolVersion: '1.0', challengeId: 'x', nonce: 'y', purpose: 'tv_claim' }; },
    async claimPairing() { throw new Error('should not be called'); },
  };
  await assert.rejects(
    () => beginBrowserPairing(badApi, { code: '48291357', cryptoImpl: crypto }),
    (err) => err.code === 'invalid_response',
  );
  await assert.rejects(
    () => createBrowserClaimant({}),
    (err) => err.code === 'crypto_unavailable',
  );
});

test('readPairCodeFromHash accepts only the TV QR fragment', () => {
  assert.equal(readPairCodeFromHash('#c=12345678'), '12345678');
  for (const bad of ['', '#', '#c=1234', '#c=12345678x', '#code=12345678', '?c=12345678', null]) {
    assert.equal(readPairCodeFromHash(bad), null);
  }
});
