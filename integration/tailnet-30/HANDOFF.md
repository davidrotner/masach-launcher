# Tailnet 3.0 trial integration handoff

## Added (owned files only plus narrow tailnet fix)

- `integration/tailnet-30/test_tailnet_30.py`, `sender_driver.mjs`, `run.sh`,
  `README.md`, `HANDOFF.md`.
- Narrow fix in `scripts/mirroring-trial/tailnet/tailnet_trial.py`:
  `_scan_serve_8454` now detects any standalone port number `8454` (including
  `Foreground` config shapes like `LocalPort: 8454`) via the strict numeric
  check and a digit-bounded text match; `_mentions_port_8454` catches
  8454-shaped targets even outside exact `:`/`/` delimiters. Production
  validation is only stricter, never weaker.
- Added regression cases for `Foreground` Serve/Funnel conflicts to
  `scripts/mirroring-trial/tailnet/tests/test_tailnet_trial.py`.

## What is exercised

Actual `tailnet_trial.py` config validation, generated hub config validation,
runtime artifact layout, synthetic server certificate validation, ephemeral
client CA generation, `TrialHubServer` peer guard, `serve_until_stop`, and
cleanup CLI; real hub SQLite/console Unix socket/pairing/mTLS/mirroring routes;
actual Node `sender-api.mjs`/`sender-core.mjs` through a test-only loopback
address/port map that preserves synthetic ts.net Host/Origin/SNI/cert identity.

Verified:
- Phone vs TV access and shared pairing paths pass the peer guard; wrong peer
  denied `403 peer_not_allowed` (including with a valid TV mTLS cert).
- Strict original Host/Origin, no proxy rewrite (`fixedUrl` keeps public origin).
- Console invite/approval, TV mTLS enrollment, room_owner phone pairing.
- Mirroring session discovery, TV physical approval, phone consent/start,
  offer/answer/ICE, phone+TV probes, phone stop, signaling clear, terminal TV
  observation.
- Actual CLI cleanup removes marked run dir + ephemeral CA + state; idempotent.
- Stale TV cert from run 1 rejected by restarted run 2 (new ephemeral CA);
  fresh enrollment succeeds.
- IPv6 ULA config/bind (`[::1]` + `127.0.0.1` same loopback port) and shared
  API path access from IPv6 phone mapping + IPv4 TV mapping; wrong peer denied.
- Foreground Serve/Funnel conflicts blocked, unrelated Foreground warned left
  untouched.

## Verification commands and evidence

- `PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/tailnet-30/test_tailnet_30.py -v`
  -> 4 tests OK (~1.2s).
- `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/mirroring-trial/tailnet/tests -v`
  -> 21 tests OK.
- `PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/mirroring-30/test_mirroring_trial_registration.py -v`
  -> 7 tests OK (no regression).

## Possible blockers / findings

- Phone-only route peer ACL does not exist in the trial guard: the guard is a
  global approved-source allowlist, so both phone/tailnet and TV/LAN peers can
  use shared `/v1/pairings/*` paths; shared enrollment works. No blocker found.
- IPv6 path works in loopback integration (dual bind same port, IPv6 peer
  canonicalization, peer guard match, Safari static + shared challenge).
- Serve conflicts: current scanner missed numeric Foreground config such as
  `{"Foreground": {"LocalPort": 8454}}`; fixed and regression-covered (existing
  recursive scan already handled `host:8454` keys, proxy strings to 8454, and
  nested TCP port maps; now any numeric 8454 value is fail-closed too).

## Remaining morning steps (not done)

- Explicit user approval and real NUC/Tailscale preflight/live `start`; real
  `tailscale cert` issue/validation and real bound tailnet/LAN listeners.
- Real iPhone Tailscale/MagicDNS, Android TV DNS/trust and renewed cert
  enrollment, real Safari sender/media capture and device S1/S2/QA10 checks.
- No real Tailscale calls, LAN binds, devices/ADB, browser, JVM, services,
  production credentials, commits, or delegation were used.
