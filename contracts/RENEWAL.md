# TV certificate renewal protocol v1 (resolved)

Status: contract decision for `contracts/v1`. This file documents the required server and TV deltas; it does not change `hub/`, `app/`, or `remote/`.

## Resolution of the `tv_claim` + empty-code ambiguity

Old behavior requested an unauthenticated `purpose:"tv_claim"` challenge and signed the enrollment transcript with an empty `code` line, then called `POST /v1/tv/certificates/renew`. This is forbidden:

- `tv_claim` and `browser_claim` are enrollment-only purposes. Enrollment transcript bytes remain unchanged: `masach-pairing-claim-v1`, `challengeId`, `nonce`, `purpose`, `code`.
- Renewal has its own purpose `tv_renewal`, its own mTLS challenge endpoint, and its own domain-separated proof prefix `masach-tv-certificate-renewal-v1`.
- A renewal request with `tv_claim`, `browser_claim`, a legacy empty-code transcript, missing/wrong purpose, wrong device/room/certificate binding, expiry or replay is rejected with HTTP 401 `pairing_failed` (no state or secret leakage).
- The existing `/v1/pairings/challenges` endpoint stays unauthenticated enrollment-only; its schema rejects `tv_renewal`.

## Endpoints and schema

### Create challenge: `POST /v1/tv/certificates/renewal-challenges`

- Requires TV mTLS (`tvMtls`). The server derives `deviceId`, `roomId`, and `authCertificateFingerprintSha256` from the authenticated client certificate and device record, never from client-supplied identity fields.
- Request body: `TvCertificateRenewalChallengeRequest` = `{ "protocolVersion": "1.0", "purpose": "tv_renewal" }`. `additionalProperties: false`; a body containing `deviceId`, `roomId`, or `certificateFingerprintSha256` is rejected.
- Response 201: `TvCertificateRenewalChallengeResponse`:
  - `protocolVersion: "1.0"`
  - `challengeId`: opaque id (`OpaqueId`)
  - `nonce`: 43-char base64url, exactly 32 random bytes, single-use
  - `purpose: "tv_renewal"`
  - `deviceId`, `roomId`: server-bound authenticated device identity
  - `authCertificateFingerprintSha256`: lowercase SHA-256 hex of the mTLS certificate DER used to authenticate this challenge request
  - `expiresAt`: UTC timestamp, at most 120 seconds after issue (`pairing.renewal.challengeTtlSeconds`)
- Rate-limited; `Cache-Control: no-store`; no proofs/keys/nonces in logs or errors.

### Renew: `POST /v1/tv/certificates/renew`

- Keeps the existing request/response shapes (`TvCertificateRenewalRequest`, `TvCertificateRenewalResponse`) and mTLS security. The request still contains `challengeId`, new `clientPublicKey` JWK (public only, `d` forbidden), and `proof`.
- The request must present a live mTLS TV identity for the same device/room as the challenge. `challengeId` must reference an existing, unexpired, unused challenge with `purpose == "tv_renewal"` and matching `device_id`, `room_id`, `auth_cert_fingerprint`, and `nonce`.
- Successful response 200 keeps `{ protocolVersion, renewedAt, enrollment }`; `enrollment` binds the new certificate chain/fingerprint/notBefore/notAfter to the same `deviceId`/`roomId` and the request's new key.

## Canonical proof transcripts

All transcripts are UTF-8, one field per line, `\n` separator, **no trailing newline**, no extra `code` field for renewal. Signatures are ES256 raw `R||S` 64 bytes, base64url without padding (86 chars). The client public JWK is canonical EC P-256 `kty/crv/x/y`.

### Enrollment (unchanged)

```
masach-pairing-claim-v1
<challengeId>
<nonce>
<purpose>            # tv_claim | browser_claim
<code>               # 8 digits
```

### Renewal (new, domain-separated)

```
masach-tv-certificate-renewal-v1
<challengeId>
<nonce>
<purpose>                                   # exactly tv_renewal
<deviceId>
<roomId>
<authCertificateFingerprintSha256>          # lowercase hex of mTLS cert DER used for challenge
<newPublicKeyThumbprintSha256>              # RFC 7638 SHA-256 lowercase hex of new clientPublicKey JWK
```

`newPublicKeyThumbprintSha256` is computed over compact canonical JSON `{"crv":"P-256","kty":"EC","x":"<x>","y":"<y>"}` with sorted keys and SHA-256. The proof must verify with the request's new `clientPublicKey`, and the transcript thumbprint must equal the thumbprint computed from that same key. The private key never leaves the TV Keystore.

Exact positive and negative bytes, including every field and the fixed synthetic signatures, are in `v1/fixtures/protocol-cases.json`. `v1/examples/valid/*` request examples reuse the positive vectors.

## Validation, expiry, replay and errors

Server validation order for renewal:

1. Resolve active/recovery TV identity from mTLS; device must not be revoked.
2. Look up challenge by `challengeId`; require `purpose == "tv_renewal"`, unused, `expiresAt > now`, and equality of bound `deviceId`, `roomId`, `authCertificateFingerprintSha256`, `nonce` to the request identity/challenge and proof transcript.
3. Validate new public JWK (EC P-256, no `d`, on curve), compute its RFC 7638 thumbprint, verify it equals the transcript field, and verify the ES256 proof with that new key over the canonical renewal transcript.
4. Inside one SQLite `BEGIN IMMEDIATE` transaction: conditionally mark the challenge used (`WHERE used=0 AND expires_at > now`), conditionally rotate the device row against its current active certificate/public key, issue/store the new certificate/key metadata, and add the old active certificate fingerprint to the recovery table. Any row-count mismatch or failure rolls back **all** writes.
5. Commit, then return the existing response shape. Never return a certificate before commit.

Rejections: invalid/unknown/expired/wrong-purpose/wrong-binding/replayed proof or challenge -> HTTP 401 `pairing_failed` (generic); expired device or expired recovery certificate -> 401 `session_expired`; unauthenticated/missing mTLS or active-only endpoint rejecting a recovery cert -> 401 `unauthenticated`; revoked device -> 403 `forbidden`; rate limit -> 429 `rate_limited`. Replay of a consumed challenge never issues a second certificate or rotation. A challenge consumed by a successfully committed rotation stays consumed.

## Atomic rotation with recovery

Server recovery model (bounded and renewal-only):

- On successful rotation commit, the old active certificate fingerprint is recorded in the recovery table (`recovery_certs` in current hub: `fingerprint`, `device_id`, `room_id`, `old_cert_not_after`, `recovery_until`, `created_at`) with `recovery_until = min(now + 300s, old_cert_not_after)`. Multiple bounded entries may exist for repeated retries.
- Recovery certificates are accepted **only** on `POST /v1/tv/certificates/renewal-challenges` and `POST /v1/tv/certificates/renew`, only for the same unrevoked device and before `recovery_until`. They are never accepted for WSS `/v1/tv` or any other TV endpoint.
- Response lost after commit, or TV validation/storage failure after receipt: TV keeps its old record/key and discards the pending new key (or keeps old until save). Because the old certificate remains recovery-valid for renewal endpoints, TV requests a **fresh** challenge/new key over old mTLS within 300s and rotates again; it never replays the consumed challenge. The old record/key is deleted only after the replacement record is validated and atomically saved.
- Transaction failure/rollback before commit: old certificate/key remains active, no new certificate is active, and challenge is not consumed (it may be retried until expiry or replaced by a fresh challenge).
- Concurrent valid renewals for the same device: transaction compare-and-swap allows exactly one commit; loser rolls back and is rejected with 401 `pairing_failed`; no partial state.
- After recovery grace expires or after local key loss/unpair: old/recovery certificate is rejected; only console re-pairing with a new random `deviceId` restores service. Device revocation remains immediate.
- Recovery certificates never broaden grants/roles and are cleaned up by sweeper. Audit records remain only `occurredAt/actionId/actionType/result` (no keys, proofs, nonces, or codes).

TV local recovery requirements:

- Generate a fresh pending Keystore key; keep the current record/key intact until the server bundle is validated (chain/key/device/room validity) and persisted.
- Persist the new record atomically **before** deleting the old Keystore key and old record. Never delete the old key first.
- On validation/save/network/lost-response failure, keep the old cert/key; do not send a stale challenge replay; do not treat an unverified response as success. Use the current old mTLS identity to call the new renewal challenge endpoint within the grace window, or require local unpair + new console pairing if grace expired.

## Server implementation deltas (`hub/`, not edited by this contract change)

- `hub/store.py`: extend `challenges` for renewal binding (`device_id`, `room_id`, `auth_fingerprint` or equivalent; `used`/`used_at`), keeping enrollment rows compatible; add `recovery_certs` table/index and cleanup query. Current hub snapshot already has these columns/table and backward migration; keep existing enroll data compatible.
- `hub/crypto.py`: keep `pairing_transcript` unchanged for enrollment; add a separate canonical renewal transcript builder with prefix `masach-tv-certificate-renewal-v1` and the seven fields above, plus RFC 7638 thumbprint helper already available as `public_jwk_thumbprint` (ensure lowercase hex). Remove the empty-code renewal transcript path.
- `hub/service.py`:
  - `create_challenge`: continue enrollment only (`tv_claim`/`browser_claim`); reject `tv_renewal` if reached.
  - Add `tv_create_renewal_challenge(device, auth_cert_fingerprint, body)` that stores `purpose='tv_renewal'`, bound device/room/auth fingerprint, fresh 32-byte nonce, expiry now+120s, separate rate-limit bucket, returns `TvCertificateRenewalChallengeResponse`. It may be called only from mTLS with `active_or_recovery` auth mode.
  - Rewrite `tv_renew_certificate(device, body, auth_cert_fingerprint)` to check the tv_renewal challenge binding/transcript/new-key thumbprint, then execute the atomic SQLite transaction described above (consume challenge + rotate device + insert recovery cert + issue cert metadata) with rollback on any failure. Use generic 401 `pairing_failed` for replay/expired/purpose/binding/proof failures; never use `tv_claim` transcript or empty code. Add sweep for expired recovery certificates.
  - `authenticate_tv`: default active-only for WSS and all other TV routes; add explicit recovery-aware path used only by the two renewal endpoints, checking `recovery_certs` unexpired (`recovery_until`, `old_cert_not_after`) and device not revoked. Revocation must fail both active and recovery auth immediately.
- `hub/web.py`: add route `/v1/tv/certificates/renewal-challenges` POST using `TvCertificateRenewalChallengeRequest`/`Response` and mTLS recovery-aware auth; update `/v1/tv/certificates/renew` to pass auth certificate fingerprint and validate against recovery table but allow recovery cert only there; add path to `_known_network_path`; keep `/v1/pairings/challenges` enrollment-only and existing response/error behavior for enrollment unchanged. All responses keep `Cache-Control: no-store`.
- `hub/config.py`/timing and tests: expose renewal TTL/recovery grace with contract defaults (120s/300s; current `Timing.recovery_grace_seconds`); existing enrollment tests must remain green (same transcript bytes, purpose enum, 5 attempts, atomic consume); add renewal test coverage using `protocol-cases.json` positive/negative vectors and transaction failure/race/recovery cases.

## TV implementation deltas (`app/`, not edited by this contract change)

- `PairingCrypto.kt`: keep enrollment `PairingProofTranscript.canonical` and prefix unchanged. Add `PairingPurpose.TV_RENEWAL("tv_renewal")` only for renewal challenge, and a separate renewal transcript builder with the distinct prefix and seven fields (deviceId, roomId, authCertificateFingerprintSha256, newPublicKeyThumbprintSha256). Replace `PairingProofTranscript.renewal(...)` empty-code behavior; never call `canonical(... code="")` for renewal. Use existing `PublicKeyJwk.thumbprintSha256Hex()` (verify exact RFC 7638 canonical JSON) for new key binding.
- `PairingModels.kt`: add renewal challenge model including `deviceId`, `roomId`, `authCertificateFingerprintSha256`, expiry; add renewal-specific validation/config bounds (TTL <=120s, clock skew).
- `TvPairingClient.kt`: add `requestRenewalChallenge(mtlsTransport)` calling `POST /v1/tv/certificates/renewal-challenges` with `{"protocolVersion":"1.0","purpose":"tv_renewal"}`; validate response protocol, purpose, nonce (32 bytes), bounded expiry, `deviceId`/`roomId` equal to current stored pairing, and `authCertificateFingerprintSha256` equal to current mTLS identity certificate fingerprint. `renewCertificate` must require a `tv_renewal` challenge bound to current device/room/cert, compute new-key transcript, sign with new key, post existing `/v1/tv/certificates/renew` body over old mTLS, and validate response binds same device/room and new key. Do not request `tv_claim` or sign empty-code transcript.
- `TvPairingStorage.kt` / `TvPairingRepository`: keep current old record/key while creating pending new key; validate renewal bundle; persist new record atomically (temp file + fsync/replace or equivalent) before deleting old Keystore key. On validation/network/save failure keep old record/key and discard pending new key; recovery uses fresh challenge over old mTLS identity within `recoveryGraceSeconds`, never replay. After grace expiry or key loss, clear/require new console pairing with new deviceId; local unpair behavior remains.
- `PairingErrors.kt` / README: keep Hebrew errors; map server 401 `pairing_failed` to generic renewal failure; document resolved gap #1 (remove note claiming `tv_claim`/empty code renewal is pending). Existing enrollment flow, `PairingPurpose.TV_CLAIM`, `PairingProofTranscript.canonical` and request bytes must not change.

## Offline validation

```bash
python3 contracts/validate.py
python3 -m unittest discover -s contracts/tests -v
```

`validate.py` validates the new schemas/examples/OpenAPI security, cross-checks constants and policy cases, recomputes exact UTF-8 transcript bytes for both domains, verifies every positive ES256 signature and every negative rejection (including legacy empty-code, wrong purpose/prefix/field order/binding, expiry, replay, recovery scope/expiry), and checks rotation recovery scenario invariants. All fixture keys/signatures are synthetic; no private keys, real keys, devices, network, builds, or service changes are used.
