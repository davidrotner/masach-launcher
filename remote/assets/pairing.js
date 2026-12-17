// Browser pairing proof (SPEC T3): ephemeral P-256 key in memory, ES256 over
// the canonical UTF-8 transcript, raw R||S signature as base64url (86 chars).
// The private key and the pairing code are never persisted or logged.

export const PAIRING_TRANSCRIPT_PREFIX = 'masach-pairing-claim-v1';

export function base64UrlEncode(bytes) {
  let binary = '';
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

export function validatePairingCode(code) {
  return typeof code === 'string' && /^[0-9]{8}$/.test(code);
}

export function buildPairingTranscript({ challengeId, nonce, purpose, code }) {
  return [
    PAIRING_TRANSCRIPT_PREFIX,
    challengeId,
    nonce,
    purpose,
    code,
  ].join('\n');
}

export async function createBrowserClaimant(cryptoImpl = globalThis.crypto) {
  if (!cryptoImpl?.subtle) {
    const error = new Error('crypto_unavailable');
    error.code = 'crypto_unavailable';
    throw error;
  }
  const keyPair = await cryptoImpl.subtle.generateKey(
    { name: 'ECDSA', namedCurve: 'P-256' },
    false,
    ['sign', 'verify'],
  );
  const exported = await cryptoImpl.subtle.exportKey('jwk', keyPair.publicKey);
  const publicKeyJwk = {
    kty: 'EC',
    crv: 'P-256',
    x: exported.x,
    y: exported.y,
  };
  if (!publicKeyJwk.x || !publicKeyJwk.y) {
    const error = new Error('crypto_unavailable');
    error.code = 'crypto_unavailable';
    throw error;
  }

  async function prove({ challengeId, nonce, purpose, code }) {
    const transcript = buildPairingTranscript({ challengeId, nonce, purpose, code });
    const data = new TextEncoder().encode(transcript);
    const signatureBuffer = await cryptoImpl.subtle.sign(
      { name: 'ECDSA', hash: 'SHA-256' },
      keyPair.privateKey,
      data,
    );
    const signatureBytes = new Uint8Array(signatureBuffer);
    if (signatureBytes.length !== 64) {
      const error = new Error('crypto_unavailable');
      error.code = 'crypto_unavailable';
      throw error;
    }
    return {
      alg: 'ES256',
      signature: base64UrlEncode(signatureBytes),
    };
  }

  return { publicKeyJwk, prove };
}

function invalidResponse() {
  const error = new Error('invalid_response');
  error.code = 'invalid_response';
  return error;
}

export async function beginBrowserPairing(api, { code, cryptoImpl = globalThis.crypto }) {
  if (!validatePairingCode(code)) {
    const error = new Error('code_invalid');
    error.code = 'code_invalid';
    throw error;
  }
  const claimant = await createBrowserClaimant(cryptoImpl);
  const challenge = await api.createChallenge('browser_claim');
  if (!challenge
    || challenge.purpose !== 'browser_claim'
    || typeof challenge.challengeId !== 'string'
    || typeof challenge.nonce !== 'string'
    || challenge.protocolVersion !== '1.0') {
    throw invalidResponse();
  }
  const proof = await claimant.prove({
    challengeId: challenge.challengeId,
    nonce: challenge.nonce,
    purpose: 'browser_claim',
    code,
  });
  const pending = await api.claimPairing({
    kind: 'browser',
    code,
    challengeId: challenge.challengeId,
    clientPublicKey: claimant.publicKeyJwk,
    proof,
  });
  if (!pending
    || pending.kind !== 'browser'
    || pending.status !== 'pending_physical_approval'
    || typeof pending.claimId !== 'string'
    || typeof pending.pollSecret !== 'string'
    || typeof pending.verificationNumber !== 'string') {
    throw invalidResponse();
  }
  return pending;
}

// QR from the TV: the pair URL carries the one-time code in the fragment
// (#c=12345678), which never reaches the server. Returns the code or null.
export function readPairCodeFromHash(hash) {
  if (typeof hash !== 'string') return null;
  const match = /^#c=([0-9]{8})$/.exec(hash);
  return match ? match[1] : null;
}
