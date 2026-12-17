# Mirroring bootstrap integration harness (isolated, test-only)

This directory is an isolated harness that exercises the **newest actual**
`trial/mirror-receiver/**` Kotlin protocol code against a **real hub on a
loopback ephemeral-TLS listener** and the **actual unmodified Safari sender JS
API via Node**. It does not edit production sources, Gradle files, production
trust, hub code, contracts, or docs.

## What runs

- `android/TrialBootstrapIntegrationDriver.kt` — targeted JVM driver compiled
  directly with the local Kotlin compiler jars (no Gradle) from:
  - `trial/mirror-receiver/.../TrialBootstrap.kt`
  - `trial/mirror-receiver/.../TrialOwnerPairing.kt`
  - `trial/mirror-receiver/.../TrialHubClient.kt`
  - `trial/mirror-receiver/.../AndroidTrialHubTransport.kt`
  - `trial/mirror-receiver/.../TrialOkHttpRouting.kt`
  - `trial/mirror-receiver/.../TrialLanRoute.kt`
  - `trial/mirror-receiver/.../SignalingPolicy.kt`
  - `trial/mirror-receiver/.../PhysicalApprovalPolicy.kt`
  - `trial/mirror-receiver/.../WireDecisionMapper.kt`
  - the shared JVM-safe `remote/pairing/**` and `remote/mirroring/**` sources.
  - `android/HarnessBuildConfig.kt` is a harness-only default-disabled
    `BuildConfig` stub matching the generated trial app configuration (LAN
    route disabled, port 8454); production builds generate the real
    `BuildConfig` from `trial/mirror-receiver/build.gradle.kts`.
  - OkHttp `4.12.1` and Okio `3.6.0` jars from the local Gradle cache.
- The driver now executes the **actual production network paths** instead of
  the previous `HttpsURLConnection` test seam:
  - `TrialBootstrapController` is constructed with its default
    `transportFactory` → `TrialPairingTransport` (OkHttp).
  - `TrialOwnerPairingController` is constructed with its default
    `transportFactory` → `TrialPairingTransport(identity.serverOrigin, config,
    identity.keyManager, lanRoute)` (OkHttp mTLS).
  - `TrialHubClient` is created through `TrialMtlsClientFactory.create(...)` →
    `AndroidTrialHubTransport` → `TrialOkHttpRouting.mtlsClient(...)` (OkHttp
    mTLS).
- `node_safari_driver.mjs` — imports the actual
  `scripts/mirroring-trial/safari/sender-api.mjs` (`createSenderApi`) and
  `sender-core.mjs` validators (`SenderAuthorizationGuard`,
  `validateSessionPayload`, `validateSignalingSnapshot`,
  `validateLocalSdp`, `validateLocalCandidate`) via Node. The wrapper only
  adapts browser `fetch` calls to `node:https` with a loopback lookup for the
  synthetic public hostname and the ephemeral test CA.
- `test_mirroring_bootstrap.py` — starts a real `HubServer` with ephemeral
  synthetic PKI/SQLite; optionally installs the explicit opt-in trial routes
  (`install_mirroring_trial`) with a fake monotonic clock; drives the console
  over its Unix socket; drives Kotlin and Node as JSON-lines subprocesses.
- `run.sh` — serial `nice -n 5` runner with JDK21 and Android SDK defaults.
  Verification was executed serialized under
  `flock /tmp/masach-night-gradle.lock` as requested.

## Test seams / fakes (nothing production is changed)

- **Fake only hardware/keystore**: `HarnessKeyStore` implements the existing
  `TvPairingKeyStore` interface with in-memory EC P-256 keys and an
  `X509ExtendedKeyManager`; private keys exist only in the harness JVM.
- **Persistent local storage is real** for the flow: `FilePairingStorage` in an
  ephemeral temp directory, including reload via a fresh
  `TrialBootstrapController`/`TvPairingRepository` after approval and checking
  owner-only file mode and no private key material in the JSON.
- **Synthetic ephemeral TLS test-only trust**: the Kotlin driver JVM is started
  with `-Djavax.net.ssl.trustStore=<temp PKCS12>` containing **only** the
  ephemeral test CA generated at runtime. This installs test-only trust into the
  harness JVM's platform trust manager, so the actual production OkHttp
  `TrialPairingTransport`, mTLS `TrialOwnerPairingController`, and
  `TrialMtlsClientFactory`/`AndroidTrialHubTransport` code runs unmodified. No
  `HttpsURLConnection` trial seam is used, no production trust store is changed,
  and production source has no `TrustAll`, trust-manager override, or custom
  `HostnameVerifier`.
- **Synthetic signaling**: realistic video-only browser offer / receiver answer
  SDP and LAN/mDNS ICE candidate fixtures; no real WebRTC media, capture, or
  browser.
- **Synthetic public hostname**: the hub has `public_origin =
  https://hub.masach.test:<random-port>` with a test cert SAN for that hostname,
  mapped to `127.0.0.1` only inside this harness (`jdk.net.hosts.file` for the
  Kotlin JVM, custom lookup for Node, resolver for Python aiohttp). No
  `/etc/hosts`, no external DNS/network. `wrong.masach.test` and
  `wrongca.masach.test` are mapped to loopback only for negative TLS tests.
- **No normal TV WSS**: the harness never opens `/v1/tv`; session discovery
  uses the actual mTLS `TrialHubClient.listSessions()` and assertions verify
  `hub.connections == {}`.

## Coverage

`test_disabled_by_default_hub_fails_closed_for_real_kotlin_and_sender`
- default hub (`mirroring_trial_enabled=false`, installer not called) still
  provides normal pairing/console routes;
- actual Kotlin bootstrap + owner-phone pairing work, then:
  - actual Safari `sender-api.mjs` `createSession` gets `404 not_found`;
  - actual Kotlin `TrialHubClient.listSessions()` gets
    `TrialTransportException(HTTP, 404)`;
  - trial static sender files stay `404` with normal security headers (no
    `display-capture`).

`test_trial_bootstrap_owner_physical_and_sender_protocol_end_to_end`
- console invitation via the real console Unix socket, actual Kotlin challenge
  + signed TV claim + console approval + enrollment verification + persisted
  independent room/device, reload from `FilePairingStorage`;
- actual Kotlin `TrialOwnerPairingController` over OkHttp mTLS creates owner
  pairing session; synthetic browser pairing claim; `fixedUrl` validated;
  **dismiss** sends no decision (claim stays pending); explicit physical
  **approve** sends exact `physicalRemoteConfirmed`/`approvalChannel`; browser
  gets `__Host-masach_session` cookie + `room_owner` grant with `device.read`;
- actual Safari sender API authenticates, sees only its own independent room,
  creates pending `3.0` session;
- discovery via actual Kotlin `TrialHubClient.listSessions()` over OkHttp mTLS
  with no normal TV WSS connection;
- pending/ready signaling returns `409`; phone cannot call TV approve (`401`);
- explicit TV physical approval + explicit phone consent + explicit start;
  TV status parser and sender-core validators agree; `canStart=false` while
  active matches hub snapshot semantics;
- authenticated sender offer/candidates (including null `sdpMLineIndex`) ->
  Kotlin `TrialHubClient.getSignaling/postAnswer/postCandidate` (including null
  `sdpMid`) -> sender snapshot/answer validation;
- phone probe through actual `SenderAuthorizationGuard` + probe replay denial;
- TV probe through actual `TrialHubClient.postProbe` +
  `WireDecisionMapper.decodeForBinding`; replay denied as error frame;
- phone `stop` teardown via actual sender API: stopped flags, signaling
  cleared, Kotlin status/error mappings, post-stop denied probe decision;
- fresh session TV teardown via actual Kotlin `TrialHubClient.stopAction(STOP)`;
- phone cannot start/read signaling after stop; no auto-restart;
- `PhysicalApprovalPolicy` default-deny outcomes verified.

`test_independent_rooms_and_wrong_room_denial`
- two consoles invitations create two independent rooms/devices/certs via the
  actual Kotlin bootstrap; both owner phones pair through actual Kotlin owner
  pairing;
- room B TV identity gets `404` on every room A TV route (list/status/approve/
  signaling/answer/candidate/stop/probe) and room A TV still sees only its own
  session;
- room B owner cookie gets `404` on room A device/session routes
  (create/status/signaling/offer/stop);
- room A owner cookie gets `404` on room B device create.

`test_lan_route_exact_host_and_dns_isolation`
- actual `TrialLanRoute.parse`/`fromOptionalProperties`/`matches`/
  `fromBuildConfig`: default-disabled stub, exact normalized host + fixed port
  8454, hostname URL (`https://<host>:8454`, never an IP URL), complete-pair and
  malformed/non-RFC1918/loopback/wildcard input fail-closed rejection;
- actual `TrialOkHttpRouting.pairingClient` and `.mtlsClient` use
  `TrialLanRouteDns` only for the exact origin host and port 8454; other
  host/other port/no-route keep `Dns.SYSTEM`, with strict no-proxy/no-redirect/
  no-cache/no-cookies/no-retry client flags;
- `TrialLanRouteDns` maps only the exact host to the configured single RFC1918
  IPv4 address and delegates every other host to the fallback resolver.

`test_okhttp_host_sni_wrong_host_wrong_ca_and_mtls_enforcement`
- actual Kotlin OkHttp bootstrap/owner mTLS/hub mTLS connections present SNI
  exactly `hub.masach.test` (never the loopback IP) as recorded by the real TLS
  server's `sni_callback`;
- wrong-host request (`wrong.masach.test`, same trusted test CA cert with SAN
  `hub.masach.test`) is rejected with `TLS`/`insecure_transport` by both actual
  `TrialPairingTransport` and actual `AndroidTrialHubTransport` mTLS, while SNI
  remains the exact wrong hostname;
- wrong-CA TLS listener on loopback is rejected by platform trust with no
  bypass;
- mTLS enforcement: `TrialPairingTransport` rejects `requiresMtls` without a
  key locally (`pairing_missing`); the real hub rejects a no-client-certificate
  request on the TV route with `401 unauthenticated` (both raw browser-context
  client and actual Kotlin `AndroidTrialHubTransport` with no client key).

## Wire issues / exact objections

The covered actual Kotlin ↔ real hub ↔ actual Safari sender wire paths matched
on the exact JSON/status/body/frame assertions above; no protocol mismatch was
observed in those paths. Concrete objections and limits remain:

1. **Loopback TLS trust uses harness-process test trust.** Production
   `TvClientIdentity.createMtlsSslContext()` and `TrialMtlsClientFactory.create`
   use the platform trust store only, and `TrialOkHttpRouting` has no test-trust
   seam. The harness runs the actual unmodified production factories/transports
   with a temporary JVM truststore containing only the ephemeral test CA. No
   production trust change or bypass was added; real Android device trust of a
   real hub CA remains unverified.
2. **The LAN route cannot be end-to-end connected on loopback.** By design
   `TrialLanRoute` accepts only an exact DNS hostname + fixed port 8454 + one
   RFC1918 IPv4 address and rejects loopback/localhost/non-RFC1918. Binding an
   RFC1918 address or changing network configuration was out of scope, so the
   route is verified at actual class construction, OkHttp client/DNS selection,
   isolation and URL/SNI-preservation level; actual TLS/enrollment/signaling is
   verified over loopback with the synthetic public hostname.
3. **`localhost`/IP origins are deliberately rejected by the receiver.**
   `ServerOrigin.parse` rejects them, and `TvPairingSessions.validateFixedPairUrl`
   rejects the hub's `/pair` URL when `public_origin` is `https://localhost:<port>`.
   This harness works around it only by using synthetic non-localhost hostname
   `hub.masach.test` with ephemeral cert SAN + local resolution; production
   still requires a real DNS name and trusted CA.
4. **No Android framework/UI/Keystore/WebRTC/device execution.** The harness
   compiles/runs the protocol/controller classes on a targeted JDK21 JVM; it
   does not instantiate `AndroidKeystorePairingKeyStore`,
   `AndroidTrialPairingStore`, `TrialReceiverActivity`, `TrialSessionRuntime`,
   `WebRtcMediaEngine`, Compose/Android AlertDialogs, or real AndroidKeyStore.
   Activity/UI wiring, WebRTC media and real device mTLS remain unverified.
5. **Synthetic signaling only.** SDP/ICE fixtures are synthetic; no real Safari
   capture, WebRTC peer connection, codec, mDNS resolution, or media path is
   exercised. `sender-core`/`sender-api` and Node are real JS execution, but
   no browser/device was used.
6. **Hub config installation quirk (observed, not a production change):**
   constructing `HubConfig(mirroring_trial_enabled=True)` auto-installs the
   trial inside `NetworkWeb.app()`; calling `install_mirroring_trial()` again
   raises `mirroring trial is already installed on this app`. This harness uses
   the explicit installer on a default-off config so it can inject a fake
   monotonic clock deterministically.
7. **Fake monotonic clock for deterministic hub timeouts.** The hub is driven
   by a harness fake clock; real wall/monotonic timeout timing and persistence
   across restart are not measured here.

## Run

```sh
flock /tmp/masach-night-gradle.lock env PYTHONDONTWRITEBYTECODE=1 nice -n 5 \
  JAVA_HOME=/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64 \
  ANDROID_HOME=/home/david/Android/Sdk ANDROID_SDK_ROOT=/home/david/Android/Sdk \
  JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2 \
  python3 integration/mirroring-bootstrap/test_mirroring_bootstrap.py -v
```

or `./integration/mirroring-bootstrap/run.sh -v` (without the external `flock`
when run directly). The harness uses only local loopback sockets, an ephemeral
Unix console socket, temporary files under the system temp dir, and a cached
targeted Kotlin compile under
`/tmp/opencode/masach-mirroring-bootstrap-kotlin`. It starts no persistent
services and makes no external network calls.
