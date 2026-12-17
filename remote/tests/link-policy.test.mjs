import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { validateLinkUrl, linkRejectionReasonPolicy, normalizeOpenMode } from '../assets/link-policy.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const casesPath = path.resolve(__dirname, '../../contracts/v1/fixtures/policy-cases.json');
const policy = JSON.parse(fs.readFileSync(casesPath, 'utf8')).linkUrls;

test('all contract valid link examples pass', () => {
  assert.equal(policy.valid.length, 6);
  for (const url of policy.valid) {
    const result = validateLinkUrl(url);
    assert.equal(result.ok, true, `expected valid: ${url.slice(0, 80)}`);
  }
});

test('all 46 contract invalid link examples fail without echoing values', () => {
  assert.equal(policy.invalid.length, 46);
  for (const url of policy.invalid) {
    const result = validateLinkUrl(url);
    assert.equal(result.ok, false, `expected invalid: ${url.slice(0, 80)}`);
    assert.equal(JSON.stringify(result).includes(url), false);
  }
});

test('rejects private and malformed IPv4/IPv6 and local names', () => {
  const invalid = [
    'https://127.0.0.1/', 'https://10.1.2.3/', 'https://192.168.1.2/',
    'https://172.20.1.2/', 'https://169.254.1.2/', 'https://100.100.1.2/',
    'https://192.0.2.1/', 'https://[::1]/', 'https://[fe80::1]/', 'https://[fc00::1]/',
    'https://[ff02::1]/', 'https://[2001:db8::1]/', 'https://[::ffff:8.8.8.8]/',
    'https://localhost/', 'https://a.local/', 'https://x.internal/', 'https://router.lan/',
    'https://example.com:8443/', 'https://example.com:0443/', 'https://user:pw@example.com/',
    'https://example.com./', 'https://example..com/', 'https:///nohost',
    'http://example.com/', 'javascript:alert(1)', 'file:///etc/passwd', 'intent://x',
  ];
  for (const url of invalid) {
    assert.equal(validateLinkUrl(url).ok, false, `should reject ${url}`);
  }
});

test('reports failure categories without echoing the URL', () => {
  assert.equal(linkRejectionReasonPolicy('https://example.com/v.mp4'), 'ok');
  assert.equal(linkRejectionReasonPolicy('https://127.0.0.1/'), 'forbidden');
  assert.equal(linkRejectionReasonPolicy('https://user@example.com/'), 'forbidden');
  assert.equal(linkRejectionReasonPolicy('https://example.com:8443/'), 'invalid');
  assert.equal(linkRejectionReasonPolicy('https://example.com/ '), 'invalid');
  assert.equal(linkRejectionReasonPolicy(''), 'invalid');
  assert.equal(validateLinkUrl(123).ok, false);
});

test('accepts public IP literals and standard port, normalizes open mode', () => {
  assert.equal(validateLinkUrl('https://8.8.8.8/path').ok, true);
  assert.equal(validateLinkUrl('https://[2606:4700:4700::1111]/path').ok, true);
  assert.equal(validateLinkUrl('https://example.com:443/path').ok, true);
  assert.equal(validateLinkUrl('https://example.com/' + 'a'.repeat(4096)).ok, false);
  assert.equal(normalizeOpenMode('player'), 'player');
  assert.equal(normalizeOpenMode('weird'), 'auto');
});
