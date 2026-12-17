# Profile 2.1 integration handoff (2026-12-16)

## Scope owned

Only `integration/profile-21/**` was added:

- `test_profile_21.py`
- `profile_driver.mjs`
- `run.sh`
- `README.md`
- `HANDOFF.md`

No production files, contracts, hub, remote, Android source, docs/agent,
configuration or existing integration files were modified. No Gradle/Kotlin,
browser automation, ADB, external network, live services, real keys/secrets,
commits or delegation were used.

## Verification run (serial, lightweight)

Command:

```sh
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/profile-21/test_profile_21.py -v
```

Result at time of handoff: **6 tests passed, 0 failed** (~4.0s).

Also run read-only:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 contracts/validate.py
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s contracts/tests -v
```

Result: contracts PASS (15 schemas, 115 valid fixtures, 67 invalid fixtures,
6/46 link policy cases, 31 OpenAPI paths); contracts unit tests 17 passed.

The initial local test run surfaced expectation mistakes in the new tests, not
hub/remote regressions (hidden-status rule for shared packages, random
per-response `supportCode`, inspecting TV frames after later driver phases).
Those assertions were corrected before the final 6/6 pass. No test is currently
failing.

## Exact integration findings

1. **Authenticated continuity and CAS work through the actual JS/API path.**
   - Pairing room 2 in the same browser session rotates both the cookie and
     CSRF; old cookie gets 401, old CSRF gets 403.
   - Sequential stale owner save returns 412 `profile_conflict` with
     `conflictSide:"target"`, expected/current ETags, current revision and
     `conflictPaths`; it does not reach the TV.
   - Truly concurrent same-ETag saves from two independent owner sessions let
     exactly one commit win (revision increments once) and return 412 to the
     other; the loser body is never persisted or overwritten.
2. **Copy permissions/preview/confirmation/merge hold end-to-end.**
   - Preview does not mutate TV/hub state; shared packages only; target-only
     packages stay at the end in relative order; missing source packages are
     listed and not copied.
   - `confirmed:false`, empty/extra acknowledged-missing IDs return 400
     `invalid_request` before any TV commit; exact set in reversed order
     succeeds.
   - Stale target and stale source ETags return 412 `profile_conflict` with
     `conflictSide:"target"` / `"source"`, correct expected/current ETags,
     revision and conflict paths.
   - Source TV receives no copy commit; source hub profile/history unchanged by
     copy; target TV receives only the final editable profile.
3. **SPEC P4 personal-field boundary has a contract nuance.**
   - Default safe copy (`order`,`hidden`) does not transfer room name, greeting
     nickname, wallpaper id, motion or selection mode.
   - Forbidden/non-profile field names (`keys`, `history`, `password`,
     `privateImages`, `sessionToken`, duplicates) and extra top-level request
     properties are rejected 400; responses/commits never contain grant/session/
     pairing/history/token/image-byte structures.
   - **Objection/ambiguity:** `contracts/PROFILE-2.1.md` §3.1–3.2 explicitly
     permits explicit transfer of `roomName`, `nickname`, `wallpaperId` when
     listed in `fields`. Our test verifies that explicit selection copies only
     those editable fields (and `copiedPackageIds: []` unless `order` selected).
     SPEC P4 says these “do not transfer by default”; PROFILE-2.1 matches the
     “by default” wording but allows explicit opt-in. If the requirement is
     meant as “never personal fields even when explicitly requested”, the
     contract currently allows that opt-in and would need a stricter rule.
4. **Family/guest isolation passed with one literal-wording observation.**
   - Family GET own room returns `view:"family_remote"`, `:family` ETag/header,
     visible apps only; hidden package ID and owner-only fields are absent.
   - Family/guest mutate/preview/copy denied 403; foreign room/unknown room are
     404 `not_found`; a session holding family on one room and owner on the
     other still requires owner on both sides of copy.
   - Owner edit after family read advances revision and family view updates
     while hidden stays filtered.
   - **Observation:** foreign-room and nonexistent-room 404 JSON are identical
     in status, code, message and `retryable`, but not byte-identical because
     `hub/util.py` generates a fresh random `supportCode` per response for both.
     This is not a room-existence oracle, but the contract wording “identical to
     a nonexistent room” holds only semantically, not literally.
5. **Dropped-ack recovery gap (hub/contract level, same for PUT and copy).**
   - Scenario: synthetic TV receives `profile.commit`, atomically persists the
     new revision locally per §2.4 step 5, then the connection/result is dropped
     before hub receives `profile.result`.
   - Observed: hub request fails closed with 503 `device_unavailable`; SQLite
     revision/profile stay unchanged (no false success). TV durable local
     revision is one higher.
   - On reconnect TV reports higher `profileRevision` in `state`; hub accepts
     that state but its profile row is still the old revision. `GET /profile`
     continues returning stale old profile. Next PUT or copy is rejected 409
     `profile_locked` because hub checks `state.profileRevision` against its old
     profile revision before sending any commit. TV receives no second commit,
     so there is no duplicate/overwrite, but **the room is wedged against
     remote writes with split brain (TV newer, hub older)**; the other room
     still works.
   - Hub generates a new `prof_...` requestId for every attempt and never
     re-sends/replays the original requestId; the TV’s 10-minute duplicate
     memory (§2.4 step 1) therefore cannot recover it. There is no hub
     reconciliation/recovery endpoint or background resolution, and §2.5
     only specifies 503/no change for timeout/disconnect without defining
     post-reconnect recovery. This is both an implementation gap and a
     contract gap that should be resolved (e.g., idempotent retry of the same
     requestId/payload, or explicit reconcile/repair flow that handles TV-ahead
     revision without blind overwrite).
   - Copy variant: target TV applied copied profile at revision 2, hub target
     remains revision 1 old profile, source hub/TV unchanged; retry copy gets
     409 `profile_locked`, no duplicate/overwrite, same wedged target room.

## Read-only comparison: contracts/PROFILE-2.1.md vs Android in-progress code

Snapshot read at 2026-12-16 ~18:26 UTC. Note: Android files were being updated
concurrently during this session (timestamps moved from missing handler earlier
to full in-progress implementation and new unit tests); re-check before relying
on line numbers. No Android compile/test was run per task scope.

### Implemented in the current Android snapshot (read-only observations)

- `app/src/main/java/io/github/davidrotner/masach/remote/profile/ProfileModels.kt`
  defines `profile.commit`/`profile.result`, editable fields, rejection codes,
  10-minute dedupe constant, ETag/expiry validation.
- `app/src/main/java/io/github/davidrotner/masach/remote/profile/RemoteProfileMapper.kt`
  maps wire profile to local `ProfileSnapshot`, including unknown wallpaper
  handling via `remoteWallpaperId`.
- `data/profile/ProfileStore.kt` has `applyRemoteProfile(expectedRevision, proposed)`
  with validation + synchronous write and durable `remoteRevision`/`remoteBaseline`;
  `data/Settings.kt` exposes it.
- `remote/session/RemoteSessionCoordinator.kt` has `handleProfileCommit` implementing
  connection/instance check, dedupe, expiry, modal/lock checks, revision+ETag
  check, wire validation, atomic apply, `profile.result`, and immediate state
  with updated `profileRevision`.
- `remote/socket/SocketProtocol.kt` parses `profile.commit`, optional
  `profileAtomicCommit` capability, builds `profile.result` and profile/state
  capability/stateRevision JSON; `TvSocketClient.kt` has `acknowledgeProfile`.
- `ui/remotehome/AndroidRemoteRuntime.kt` wires profile port/hooks and
  advertises `TvProfileCapabilities(atomicCommit = true)`.

### Android findings / objections

1. **Valid contract nicknames with leading/trailing whitespace are rejected
   by Android local validation.** `ProfileWireValidation` accepts any nickname
   ≤32 code points without controls (matching
   `contracts/v1/schemas/profile.schema.json`), and `RemoteProfileMapper` passes
   it unchanged. `ProfileValidator.validate` in
   `data/profile/ProfileSchema.kt:116` requires
   `snapshot.nickname == HebrewDate.cleanNickname(snapshot.nickname)`, and
   `cleanNickname` in `util/HebrewDate.kt:26-30` trims whitespace. Thus a
   hub-accepted profile nickname such as `" דנה "` or `"abc "` would be rejected
   by the TV with `invalid_profile` instead of applied. Consider normalizing
   contract strings consistently or comparing against schema semantics rather
   than local trim policy before rejecting.
2. **First profile commit can overwrite unsynced local TV edits while
   `remoteBaseline == null`.** `ProfileStore.updateSnapshot`
   (`ProfileStore.kt:36-43`) does not mark local drift or initialize a baseline.
   `applyRemoteProfile` only checks local drift inside
   `if (stored.remoteBaseline != null && stored.snapshot != stored.remoteBaseline)`
   (`ProfileStore.kt:77`). After migration/fresh install, `remoteBaseline` is
   null; local TV edits before the first remote commit leave it null, so the
   first hub `profile.commit` with `expectedRevision=0` passes the skip and
   overwrites local changes, contrary to §2.4 step 3 “do not overwrite a local
   change or competing save.” Initialize baseline/drift tracking for existing
   local snapshots or reject when baseline is null and local state differs from
   the initial expected profile.
3. **Expiry check uses wall-clock `Instant`, not monotonic time.**
   `RemoteSessionCoordinator.handleProfileCommit` checks
   `!now.isBefore(commit.expiresAt)` where `now` comes from the injected clock;
   §2.4 step 1 asks for monotonic expiry checking against `expiresAt`. A wall
   clock adjustment/skew can accept an expired commit or reject a fresh one.
4. **Dedupe fingerprint includes connection/issued/expires envelope fields.**
   `profileCommitFingerprint` hashes `connectionId`, `issuedAt`, `expiresAt`,
   etc., and stale-instance is checked before the dedupe lookup. If the hub
   ever recovers a dropped ack by resending the same `requestId` after reconnect
   with a new `connectionId`/timestamps, Android would return `stale_instance`
   or `duplicate_conflict`, not the stored `duplicate:true` result. Also the
   dedupe cache is in-memory only (lost on process restart). Hub currently does
   not replay, so this is a future-recovery compatibility objection.
5. **Verification gap:** Android unit tests for the new profile work appeared
   during this session in
   `app/src/test/java/io/github/davidrotner/masach/remote/profile/ProfileProtocolTest.kt`
   and `RemoteProfileCoordinatorTest.kt` (earlier in the session the directory
   was empty). They were not read in full or executed here; Android
   profile 2.1 wire/coordinator/storage behavior remains unverified by this
   scope, and Gradle/Kotlin was intentionally not run. There is also no visible
   test in the snapshot for the two data-layer concerns above (whitespace
   nickname rejection and null-baseline local drift overwrite); verify against
   the Android tests before trusting that path.
6. **Documentation stale relative to in-progress Android code:** `docs/SERVER.md`
   lines 31 and 111 still state Android does not implement the atomic
   `profile.commit` handler, while the current tree now contains that handler.
   Not edited here (outside owned scope).

## Notes for next session

- Do not edit production code without a new scoped task; this handoff is
  test-only.
- If recovery behavior is to be tested against Android, the hub/Android
  duplicate-replay coexistence questions above need a contract decision first.
- Keep `integration/remote-hub/**` untouched; these tests import its harness
  read-only.

---

# Follow-up handoff: 2.1 dropped-ack recovery, P4 alignment, Android read-only match (2026-12-16)

## Outcome

Dropped-ack recovery is implemented in the hub and aligned with the **actual
Android TV implementation** now in the tree. No new WSS message type was added:
recovery uses the existing `profile.commit` / `profile.result` frames and the
TV's durable applied receipt / `duplicate:true` replay semantics. The previous
wedged-state tests were converted to positive recovery tests; negative
divergence/revocation/expiry cases are retained.

## Scope / files changed

- **Hub profile code only:** `hub/service.py`, `hub/store.py`, `hub/config.py`,
  `hub/tests/test_profile_21.py`, `hub/README.md` (profile bullet).
  Existing concurrent D3 work in shared hub files (screenshots/local field
  typing/audit/etc.) was preserved; all hub tests pass (100/100).
- **Contracts profile schemas/docs:** `contracts/PROFILE-2.1.md`,
  `contracts/README.md`, `contracts/v1/policies/constants.json`,
  `contracts/v1/openapi.json` (profile/TV descriptions),
  `contracts/v1/examples/valid/ws-client-profile-result-applied-duplicate.json`,
  `contracts/v1/examples/invalid/ws-client-profile-result-duplicate-rejected.json`,
  `contracts/v1/fixtures/manifest.json`, `contracts/validate.py`,
  `contracts/tests/test_profile_contract.py`.
  No new profile message/schema was invented. Concurrent D3 screenshot/local
  contract additions in shared files were preserved (validator/tests pass).
- **Integration/profile-21:** `test_profile_21.py`, `profile_driver.mjs`,
  `README.md`, this `HANDOFF.md`.
- `integration/remote-hub/**` untouched. No Android/JVM/Kotlin edits, no
  Gradle, devices, browser automation, external network, real keys/secrets,
  commits or delegation. Android was read only for alignment.

## Recovery design (actual behavior)

1. **Durable bounded pending before send** (`pending_profile_commits` table):
   before `profile.commit` the hub persists `request_id`, `device_id`,
   `room_id`, `operation` (`write`|`copy`), origin target grant id, copy safe
   metadata (`sourceDeviceId`, `sourceGrantId`, fields/package result lists),
   `expected_revision`, `expected_etag`, exact canonical editable profile JSON,
   SHA-256 digest, `created_at`, `expires_at`.
   Bounds: one pending row per device (unique index), max total 64, TTL 10 min
   (`profile.pendingCommitTtlMs=600000`, timing override for tests), sweep and
   access cleanup; no keys/sessions/tokens/passwords/pairing/history/private
   image bytes. Existing unresolved pending blocks a new write/copy with
   `409 conflict` (fail closed, no replacement).
2. **No false success:** timeout, disconnect, malformed/lack of ack and TV
   rejection still return 503/409 without changing `profiles`,
   `profile_history`, room name or audit ok. Applied direct ack finalizes the
   profile/room/history and deletes pending atomically in one SQLite
   transaction. Rejection deletes pending without profile change. Invalid ack
   keeps pending for reconciliation.
3. **Reconnect reconciliation matches Android:**
   - On the first `state` of a fresh authenticated connection for the same
     device/room: if `state.profileRevision == expectedRevision` (and no
     in-flight commit) the TV authoritatively says the pending operation was
     never applied; hub deletes pending, audits rejected, and sends no replay.
   - If `state.profileRevision > expectedRevision`, hub sends a replay of the
     **exact same operation** with the **same `requestId`**,
     `expectedRevision`/`expectedEtag`, and exact profile content, with fresh
     `connectionId`/`targetInstanceId`/`issuedAt`/`expiresAt`. No content edit,
     no new requestId, no new user edit replay.
   - Hub never infers success from `state.profileRevision`. It persists only on
     an explicit validated `profile.result` with `status:"applied"`,
     `duplicate:true`, same `requestId`, `revision == expectedRevision+1`, owner
     ETag matching, `rejection:null`, while the durable pending row still
     matches device/room/operation/revision/content digest, the origin (and
     copy source) grants are active, device is not revoked, and hub profile is
     still at `expectedRevision`.
   - `duplicate:false` on replay, mismatched requestId/revision/ETag/content,
     `rejected` (`revision_mismatch`, `profile_locked`, `duplicate_conflict`,
     ...), new local TV edit/drift, revoked/expired grants or TTL expiry fail
     closed: no hub write, no overwrite. Valid rejected response or lower
     reported revision clears pending; bad/mismatched ack leaves pending until
     TTL/reconnect. A TV ahead with a newer local edit stays untouched; hub
     keeps old profile and future writes remain fail-closed `409 profile_locked`.
4. **Revocation/expiry:** device revoke deletes pending rows for the device and
   fails in-flight commit; granting revoke deletes pending rows whose origin
   grant or copy-source grant was revoked and fails in-flight commit; sweep
   deletes expired rows with audit rejected. No pending survives revocation.

## Android read-only alignment (checked after T3 update)

Snapshot read read-only from:
- `app/src/main/java/io/github/davidrotner/masach/remote/profile/README.md`
- `app/src/main/java/io/github/davidrotner/masach/remote/profile/ProfileModels.kt`
- `app/src/main/java/io/github/davidrotner/masach/data/profile/{ProfileSchema,ProfileStore,ProfileCodec}.kt`
- `app/src/main/java/io/github/davidrotner/masach/data/Settings.kt`
- `app/src/main/java/io/github/davidrotner/masach/remote/session/RemoteSessionCoordinator.kt`
- `app/src/main/java/io/github/davidrotner/masach/remote/socket/{SocketProtocol,SocketModels,TvSocketClient}.kt`
- `app/src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidRemoteRuntime.kt`
- Android profile tests (not executed here).

Current Android matches the chosen hub recovery without Android code changes:

- Runtime advertises `TvProfileCapabilities(atomicCommit = true)` in hello/state;
  hub uses that capability only to permit replay after reconnect, never to skip
  an applied ack.
- `handleProfileCommit` computes a stable `operationFingerprint` from
  `expectedRevision`, `expectedEtag` and all editable profile fields, excluding
  `connectionId`/`targetInstanceId`/`requestId`/timestamps.
- Durable `remoteAppliedReceipt` (`requestId`, `operationFingerprint`,
  `revision`, `etag`, `completedAt`) is persisted in the same atomic
  `ProfileStore.applyRemoteProfile` commit as the local profile/baseline; comes
  back after restart.
- Durable receipt is checked before transport envelope/expiry/revision checks;
  if fingerprint matches and local state is still clean (`profileRevision ==
  receipt.revision`, non-null baseline, snapshot == baseline) it returns
  `profile.result` `status:"applied"`, `duplicate:true`, stored
  `revision`/`etag`, incoming `requestId`, no reapply. If local state drifted it
  refuses recovery and normal revision checks reject (`revision_mismatch`);
  same requestId/different operation gives `duplicate_conflict`.
- Reconnect `onHelloAck` publishes `state.profileRevision` from durable local
  revision, which triggers hub's safe replay only when ahead.

Exact hooks future TV implementations must preserve: `capabilities.profile.atomicCommit:true`;
atomic durable `remoteAppliedReceipt` alongside profile baseline/revision;
duplicate check before stale-envelope/expiry/apply; `duplicate:true` response
with stored revision/etag and incoming requestId; refusal on local drift; no
reapply/no rewrite on duplicate; immediate truthful `state.profileRevision`.
**No necessary Android code change identified** for hub recovery. Documentation
only: `app/src/main/java/io/github/davidrotner/masach/remote/profile/README.md`
still says “forthcoming contract recovery decision” / “current hub does not
replay”; that prose is stale after this handoff (file left read-only). Also
`docs/SERVER.md` still contains the older Android-not-implemented wording
(outside edited scope). The earlier Android objections (whitespace nickname,
null-baseline drift overwrite, wall-clock expiry, envelope-in-fingerprint) are
resolved in the current read-only snapshot; no Android test run was performed.

## SPEC P4 personal fields decision

`docs/spec/SPEC.md` P4 says room name, keys, greeting and private images “do not
transfer **by default**” (`אינם עוברים כברירת מחדל`). Therefore the actual spec
is enforced as:

- safe default `order`+`hidden` never transfers `roomName`, `nickname`,
  `wallpaperId` (verified by integration preview and hub/copy tests); personal
  fields transfer only when explicitly selected in `fields`;
- keys/passwords/sessions/grants/history/pairing/tokens/`privateImages`/image
  bytes are not profile fields and are rejected `400 invalid_request` even in
  explicit requests; `wallpaperId` is an identifier, not image bytes;
- constants and docs now state this explicitly (`personalFieldsDefaultExcluded`,
  `allowsExplicitPersonalProfileFields`, `privateImageBytesAllowed:false`), and
  contract tests assert it.

## Verification (serial, lightweight, loopback only)

- `PYTHONDONTWRITEBYTECODE=1 python3 contracts/validate.py` → **PASS**:
  16 schemas, 137 valid fixtures, 81 invalid fixtures, 6/46 link policy cases,
  35 OpenAPI paths (final run; concurrent D3 fixtures preserved).
- `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s contracts/tests -v`
  → **21 passed**.
- `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest hub.tests.test_profile_21 -v`
  → **9 passed**.
- `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s hub/tests -v`
  → **100 passed** (includes concurrent D3 local-field/screenshot tests).
- `PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/profile-21/test_profile_21.py -v`
  → **7 passed** (~7.0s) against real hub + snapshot JS API on loopback.
- `npm --prefix remote run test:unit` → **47 passed**.

No Gradle/Kotlin/Android test, device, external network, real keys/secrets,
browser automation, commits or delegation were run.
