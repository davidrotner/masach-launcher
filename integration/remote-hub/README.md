# Remote/hub integration tests (test-only)

Reproducible cross-component tests for the actual Python `hub/` service and the
actual `remote/assets/{api,domain,pairing}.js` modules driven through Node.

## Run

```sh
./integration/remote-hub/run.sh
```

or:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 integration/remote-hub/test_remote_hub.py
```

Requirements (all local, no downloads):
- Python 3.11+ with `aiohttp`, `cryptography`, `jsonschema` (the hub's existing
  local dependencies).
- `node` (18+, tested on 24) for the actual remote ES modules and Node WebCrypto.
- `java` and the local Gradle cache's Kotlin compiler/standard library jars
  (the same jars already used to build `app/`). The harness compiles the real
  `app/src/main/java/.../remote/commands/*.kt` plus
  `android/AndroidWireCheck.kt` into an ephemeral `/tmp/opencode` cache keyed by
  source hashes. It never edits app sources or downloads compiler jars.

## Isolation and reproducibility

- Each test creates a fresh temporary directory with a temporary SQLite DB and
  ephemeral test-only PKI (`hub.tls_dev.generate_test_pki`).
- The hub runs on `127.0.0.1` with a random loopback port and real HTTPS/WSS.
- Node's `https.request` trusts only the ephemeral test CA passed in the config.
  No system trust store is modified and no external network is used.
- Synthetic mTLS TVs are enrolled through the real console/TV pairing flow with
  in-memory EC keys and temporary client certificates.
- `remote/` is snapshotted once at test process start for both hub static
  serving and Node imports, so parallel edits to `remote/**` cannot make a test
  run mix versions. Static tests parse the snapshot HTML's local `src`/`href`
  references dynamically and fetch/compare each served asset, so additions or
  removals under `remote/` are tested without hardcoding a file list.
- No browser automation, real device, ADB, real service, external network,
  production key/secret, or production edit is used.

## What is covered

| Test | Coverage |
|---|---|
| `test_static_serving_actual_remote_snapshot` | Same-origin static HTML/JS/CSS/fonts/icons, `/pair`, manifest, no-store/CSP/no-CORS/no-sniff headers, traversal/405 fail-closed, loopback bind + temp SQLite |
| `test_session_bootstrap_real_webcrypto_pairing_and_physical_decision` | unauthenticated bootstrap, Node WebCrypto `beginBrowserPairing`, TV pairing session via mTLS, wrong verification number rejection, physical OK decision, one-time cookie delivery/flags, replay consumed, session/CSRF/grant, `pairing.pending` WSS |
| `test_two_rooms_and_second_grant_same_browser_session` | pairing two rooms via authenticated continuity in the same browser session; two distinct room grants/devices; session token + CSRF rotation; old cookie 401 and old CSRF 403; new CSRF accepted; claim replay consumed |
| `test_role_restrictions_command_and_guest_link_semantics` | owner/family/guest permissions from actual remote `domain.js`, profile views, family denials, guest link physical mode/single-item consumption, authenticated top-level role/grantId on WSS frames, guest own terminal receipt after consumption with session/control denied |
| `test_multiroom_continuity_roles_revoke_logout_and_guest_receipt` | same browser owner+family per-room profiles/denials, cross-room revoke denied, different-session and unauthenticated merge attempts fail closed, bound guest claim rotation, TV revoke of one room preserves other grants, multi-grant logout preserves grants, independent unauthenticated session |
| `test_command_and_update_status_end_to_end` | receipt vs applied/rejected/cancelled terminal statuses, idempotency/conflict, local modal cancel, update state/verified view, check/setMode acknowledgement/rejection, no remote `install` |
| `test_switching_logout_and_revocation_semantics` | per-room targeting/routing, explicit owner/family/guest `api.logout()` cookie/CSRF clearing, owner grant revoke idempotency, console device revoke `revoked` + WSS 4403 + session/mTLS invalidation |
| `test_emitted_wss_frames_parse_with_actual_android_command_wire_parser` | every emitted `command`, `command.cancel`, `update.command` parsed by the real compiled Android `CommandWireParser` |
| `test_mixed_role_commands_on_one_connection_with_android_gate` | owner/family/guest commands on one TV connection fed to the real compiled Android `CommandGate` (authenticated top-level per-command role/grantId contract, no expiry diagnostic copy) |

## Current status

Last verified in the reduced-load Python/Node pass on 2026-12-16 (actual isolated
loopback hub + actual remote JS snapshot; Android Kotlin compilation tests
excluded from that pass). A later 2.1 serial `nice -n 5` non-Kotlin pass ran the
7 Python/Node methods with the synthetic TV actor auto-acking the new typed
`profile.commit` frame; all 7 passed, and the two Kotlin-compilation methods were
not run:

- All Python and Node integration tests except the two Kotlin-compilation
  methods pass, including multi-room authenticated continuity/session rotation,
  per-room role+grant separation, cross-room revoke denial, single-grant revoke
  preserving the rest of the session, multi-grant logout, bounded single-use
  guest terminal-first receipt read without continued control, live
  `app.catalog`, UTC wall-clock expiry, and authenticated top-level
  `role`/`grantId` on `command`/`update.command`.
- The Android `CommandWireParser` and mixed-role `CommandGate` integration
  tests now assert the authenticated top-level `role`/`grantId` contract
  directly (no expiry diagnostics) and expect `CommandGate` to honor each
  frame's authenticated role; they were not executed in the reduced-load pass
  to avoid Kotlin compilation.
- No browser automation, real device, ADB, external network, production key or
  service is used by these tests. UI/browser behavior and on-device Android
  wiring remain separate verification gaps.
