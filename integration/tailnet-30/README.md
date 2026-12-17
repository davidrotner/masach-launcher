# Tailnet 3.0 trial integration (isolated loopback)

This directory owns an overnight, test-only integration of the actual
`scripts/mirroring-trial/tailnet/tailnet_trial.py` helper with the real Python
hub and the actual unmodified Safari sender JS API through Node.

No real Tailscale calls/changes, LAN/wildcard binds, devices, ADB, browser,
JVM, services, production credentials, commits, delegation, or external
networking are used.

## How isolation works

- A synthetic ts.net hostname (`nuc-overnight.tail12345.ts.net`) and synthetic
  ephemeral server/client PKI are generated locally. The public origin stays
  exactly `https://nuc-overnight.tail12345.ts.net:8454`; only the test listener
  bind (`127.0.0.1` or `[::1]`/`127.0.0.1`) and port are remapped to
  loopback/ephemeral for the test server config. The production generated
  config is still built and validated first with the real
  `validate_generated_hub_config` / `HubConfig` checks and the literal hub
  config is written to the run directory.
- The actual `tailnet_trial` peer guard (`TrialHubServer` via
  `make_trial_hub_server`) is installed with its explicit
  `allow_loopback_for_tests=True` mode. Test-only address mapping maps the
  synthetic phone (`100.100.1.3`), TV (`192.168.1.50`), and an unapproved peer
  to distinct loopback source addresses (`127.0.0.2`, `127.0.0.3`, `127.0.0.4`,
  and `::1` in the IPv6 test). Production `normalize_peer_allowlist` is
  asserted to reject loopback and to accept only the synthetic peers.
- Python clients connect with a test-only resolver mapping only the synthetic
  hostname to loopback while keeping TLS SNI/hostname verification and the
  literal `Host`/`Origin` headers unchanged. The Node sender driver performs
  the same loopback/port mapping with `node:https`, preserving the synthetic
  URL host, `Host`, `Origin`, TLS SNI, and certificate hostname verification.

## Covered assertions

- **Phone vs TV access / shared paths:** the tailnet-mapped phone and
  LAN-mapped TV both pass the peer guard on shared pairing challenge/claim/
  status paths; phone browser endpoints and TV mTLS endpoints still enforce
  their normal authentication (phone without client cert gets `401`, TV
  without cookie gets `401`). A wrong loopback peer is denied
  `403 peer_not_allowed` on Safari/static, shared API, and even with a valid
  TV mTLS certificate.
- **Strict original Host/Origin:** exact synthetic `Host`
  (`nuc-overnight.tail12345.ts.net:8454`) and `Origin`
  (`https://nuc-overnight.tail12345.ts.net:8454`) are required despite the
  loopback ephemeral port; wrong Host (`evil.example`, bare hostname, extra
  port), wrong Origin, and missing browser Origin mutations are `403`
  (`host_not_allowed` / `origin_not_allowed`). TV pairing `fixedUrl` keeps the
  original public origin and Safari sender headers include
  `display-capture=(self)`.
- **Console invite/approval, mTLS TV enrollment, room_owner pairing:** real
  console Unix-socket invitation/pending/approval, synthetic TV key challenge/
  claim/status enrollment certificate signed by the ephemeral client CA,
  mTLS pairing-session approval, and room_owner browser pairing grant/session
  cookie/CSRF.
- **Mirroring discovery/approval/probes/stop/cleanup:** actual Node
  `sender-api.mjs` / `sender-core.mjs` authenticate, create pending session,
  TV mTLS lists/discovers it, TV physically approves, phone consents/starts,
  offer/ICE/answer signaling exchanges, phone guard probe + TV probe decisions,
  phone stop stops the session and clears signaling, TV observes terminal
  stopped state, then the actual cleanup CLI removes only the marked run
  directory (including ephemeral CA files) and state file and is idempotent.
- **Stale cert after restart:** run 1's TV certificate is rejected at TLS
  handshake by a restarted run 2 with a new ephemeral client CA; fresh
  enrollment under run 2's CA succeeds.
- **IPv6:** a trial config with IPv6 Tailscale ULA address/peer passes
  preflight/config validation, actually binds `[::1]` and `127.0.0.1` on the
  same loopback port, accepts shared API requests from the IPv6-mapped phone
  and IPv4-mapped TV, serves the Safari sender over IPv6, and rejects a wrong
  peer.
- **Serve/Foreground conflicts:** synthetic `tailscale serve status --json`
  fixtures with `Foreground` port `:8454`, proxy to `127.0.0.1:8454`,
  nested `TCP.8454`, `LocalPort: 8454`, and a truthy `Funnel` are blocked;
  unrelated `Foreground` entries warn and are left untouched.

## Run

```sh
./integration/tailnet-30/run.sh -v
# or
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/tailnet-30/test_tailnet_30.py -v
```

Requirements: local Python with hub dependencies (`aiohttp`, `cryptography`,
`jsonschema`) and local Node 18+ (tested Node 24). Everything is loopback-only.

## Remaining before a real trial

Real `tailscale status`/`serve status`/`tailscale cert` on the NUC, explicit
user approval for a real bounded `start`, real iPhone/Tailscale and Android TV
device validation, TV DNS/trust for the synthetic-style ts.net name/renewed
cert, and real Safari/media/S1/S2/QA10 verification remain morning work. This
suite proves the loopback integration and helper behavior only; it does not
claim a real tailnet or device capability.
