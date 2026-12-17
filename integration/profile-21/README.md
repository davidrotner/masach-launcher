# Profile 2.1 end-to-end integration tests

Reproducible tests for the actual Python `hub/` and the actual
`remote/assets/{api,domain,pairing}.js` profile API, driving two isolated
synthetic mTLS TVs on ephemeral loopback with temporary PKI and SQLite.
They reuse `integration/remote-hub/harness.py` (`IntegrationEnv`, `TVActor`)
and snapshot `remote/` once per test process.

## Run

```sh
./integration/profile-21/run.sh
```

or:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 integration/profile-21/test_profile_21.py -v
```

Requirements: the hub's existing local Python packages (`aiohttp`,
`cryptography`, `jsonschema`) and `node` 18+. No Gradle/Kotlin compile,
browser, ADB, external network, real keys/secrets, services or delegation
are used.

## Files

- `test_profile_21.py` — 7 serial integration tests. Uses
  `integration/profile-21/**`; imports the existing remote-hub harness
  read-only. The local `DroppingActor` mirrors Android's durable applied
  receipt / `duplicate:true` replay semantics.
- `profile_driver.mjs` — Node driver importing the actual snapshot
  `api.js`/`domain.js`/`pairing.js` via ephemeral loopback HTTPS with the
  temporary test CA. It performs real WebCrypto browser pairing for every
  role, uses `api.getProfile`, `putProfile`, `previewProfileCopy`,
  `copyProfile` and validates responses with `domain.deriveProfile*`.
- `HANDOFF.md` — implementation handoff, findings, Android read-only alignment,
  P4 decision, verification results and residual notes.

## Coverage

| Test | What it verifies |
|---|---|
| `test_authenticated_continuity_owner_edit_and_stale_concurrent_saves` | Same browser session adds owner grants for two rooms via actual pairing.js; cookie+CSRF rotate; old cookie 401, old CSRF 403; owner edits both rooms; two owner sessions sequential stale save (412 `profile_conflict`, details conflictSide/etags/paths) and truly concurrent same-ETag saves (one 200 revision+1, one 412; no overwrite); TV commit frames valid and only for winners |
| `test_owner_copy_preview_explicit_missing_confirmation_and_stale_sides` | Owner copy preview merge rules (`sharedPackageIds`, missing ids, preserved target-only order, hidden), explicit missing-app confirmation rejects missing/extra ack and `confirmed:false` with no TV commit, stale target and stale source `412 profile_conflict` with `conflictSide=target/source`, refreshed preview and exact-set ack succeeds, source TV never receives copy commit |
| `test_copy_p4_personal_fields_default_explicit_and_forbidden_requests` | Default `order`+`hidden` copy preserves target roomName/nickname/wallpaper/motion/selection; forbidden/non-profile field names and extra top-level fields return 400; explicit allowed `roomName`/`nickname`/`wallpaperId` transfers only those fields per SPEC P4 “by default” wording and PROFILE-2.1, never keys/session/history/pairing/tokens/private image bytes; source TV untouched |
| `test_family_guest_isolation_and_role_denials` | Family GET returns `family_remote` visible-only projection with hidden package filtered and `:family` ETag; family/guest PUT/preview/copy denied 403; cross-room/unknown 404 generic; owner+family session still requires owner on source and target; owner edit after family read advances revision and keeps hidden filtered |
| `test_dropped_ack_put_reconnect_replay_duplicate_receipt_recovers_and_next_edit_works` | TV applies `profile.commit` locally then drops connection before `profile.result`; original HTTP returns truthful 503 and hub stays revision 0; TV reconnects with `profileRevision:1`; hub replays the exact same `requestId`/`expectedRevision`/content with fresh connection envelope; only explicit `profile.result` `applied`+`duplicate:true` persists revision 1; stale retry is 412 and a fresh edit with recovered ETag succeeds at revision 2; TV did not reapply, other room unaffected |
| `test_dropped_ack_copy_reconnect_replay_duplicate_receipt_recovers_target` | Same dropped-ack recovery for cross-room copy: target TV applies copied profile at revision 2, hub returns 503 and target remains revision 1; exact copy replay gets `duplicate:true` and hub target recovers revision 2 with proposed order while source hub/TV stay unchanged; stale retry is 412 and next target edit succeeds at revision 3; no source TV copy commit |
| `test_dropped_ack_put_local_diverged_replay_refused_no_stale_overwrite` | TV has a newer local edit after the dropped apply; replay is refused (`revision_mismatch`), hub clears pending and stays at revision 0 with no stale overwrite; stale and fresh-looking writes fail closed 409 `profile_locked`; no duplicate reapply |

## Notes

- Changes are limited to hub profile implementation/store/config, contracts
  profile schemas/constants/docs/examples/tests, hub profile tests, and this
  integration directory. `integration/remote-hub/**` is untouched.
- The two synthetic TVs use ephemeral in-memory EC keys, ephemeral client
  certificates and random loopback ports per test.
- `TVActor` is subclassed locally in `test_profile_21.py` for the drop-ack
  replay/divergence scenarios.
