# Masach Remote — outgoing TV WSS mTLS socket (2.0)

This package implements the outbound Android TV WebSocket client for
`contracts/v1` `wss://<paired-origin>/v1/tv` over OkHttp 4.12.1. It does not
wire Home, the manifest, UI, update engine or pairing screens; it supplies the
API for that later integration.

## Security and protocol boundary

- `SocketEndpoint`/`pairedSocketEndpoint` derive only the exact paired
  `ServerOrigin` + `/v1/tv` (HTTPS origin normalized to WSS). Any other endpoint
  is rejected before a request is made.
- `OkHttpSocketConnector` uses the paired `TvClientIdentity.keyManager` and the
  platform `TrustManagerFactory` trust store. OkHttp's strict default hostname
  verifier checks the original paired host; there is no trust-all or
  hostname-verifier override. Redirects, SSL redirects, proxy fallback,
  connection retry, cache, cookies and OkHttp ping-as-heartbeat are disabled.
- Text frames only. UTF-8 JSON frames are bounded to 64 KiB, parsed strictly
  (duplicate keys/trailing data/ambiguous numbers rejected), and binary frames
  are rejected with close 1003. `CommandWireParser` remains the single closed
  command/update/cancel parser. Outbound frames use a bounded queue
  (`maxQueueFrames`/`maxQueueBytes`) and are never replayed after disconnect.
- Errors are redacted (`SocketError`, `SocketParseException`,
  `SocketServerError`, `PairingPendingEvent.toString`): no raw frame, URL,
  package name, pairing code, secret, server text or close reason.

## Lifecycle and timers

- `hello` advertises protocol range `1.0`, app version, closed capabilities and
  monotonic `stateRevision`. `hello.ack` is checked against the paired
  `deviceId`, per-process `instanceId`, negotiated `1.0`, fixed heartbeat
  15s/45s and hub constants. `hello.reject` or close `4400` enters terminal
  `PROTOCOL_MISMATCH`, disables communication and provides the upgrade message;
  no reconnect occurs.
- Heartbeat is sent every 15s with `sentAt`, `stateRevision` and
  `lastAppliedSequence`; any valid server message resets the 45s timeout. A
  timeout marks `available=false`, reports `lastSeen`, closes with `4408` and
  reconnects.
- Reconnect uses exponential base delay with 20% jitter, capped at 60s
  (`ReconnectPolicy`), injectable clock/scheduler/random; no wake lock and no
  process-level Android dependency. Successful `hello.ack` resets backoff.
- `start()`/`stop()` cover Activity/process lifecycle. `handleLocalUnpair()`
  stops permanently. Server `revoked` or close `4403` enters terminal
  `REVOKED` and calls `onRevoked` (host calls
  `TvPairingRepository.handleServerRevocation()`). Certificate expiry/not-yet-
  valid stops communication with a terminal certificate state; renewal uses a
  new identity/client after `TvPairingRepository.completeRenewal`.

## API sketch for later wiring

```kotlin
val identity = pairingRepository.createMtlsIdentity()
val client = TvSocketClient(
    identity = identity,
    config = TvSocketConfig(
        app = TvVersionInfo(versionName, versionCode, channel, gitRevision),
        capabilities = TvDeviceCapabilities(),
        initialStateRevision = persistedRevision,
    ),
    hooks = object : TvSocketHooks {
        override fun onHelloAck(ack: HelloAck) { /* sendState(hostState) */ }
        override fun onPairingPending(pending: PairingPendingEvent) {
            // host opens physical approval modal via existing pairing UI
        }
        override fun onCommand(command: ServerMessage.Command) {
            // val decision = gate.handle(command, now)
            // gate terminal -> client.acknowledgeCommand(terminal)
        }
        override fun onCommandCancel(cancel: ServerMessage.Cancel) { /* gate */ }
        override fun onUpdateCommand(command: ServerMessage.UpdateCommand) { /* update port */ }
        override fun onRevoked(event: RevokedEvent) { /* local pairing cleanup */ }
        override fun onProtocolMismatch(info: ProtocolMismatchInfo) { /* upgrade UI */ }
        override fun onStatus(status: TvSocketStatus) { /* rooms/status UI */ }
        override fun onError(error: SocketError) { /* redacted message/support code */ }
    },
)
client.start()

client.sendState(deviceState)                  // hello/stateRevision stays monotonic
client.sendUpdateState(updateStateJson)        // UpdateState object JSON
client.acknowledgeCommand(terminal)            // command.result matching hub
client.acknowledgeUpdate(terminal)             // update.result matching hub
client.stop()                                  // lifecycle stop; no reconnect
```

Hooks run synchronously under the client lock; do long work and modal/UI
dispatch on the host's own executor/thread. Only physical remote events may
approve local modals (via the existing pairing/command gates); the socket never
approves anything.

## Verification

Tests under `app/src/test/java/io/github/davidrotner/masach/remote/socket/` use
`contracts/v1` fixtures, deterministic clocks/schedulers/fake connections and an
isolated loopback mTLS WebSocket server with runtime-generated ephemeral keys
(JDK `keytool`, no checked-in secrets, no external network/devices). The
OkHttp message callback allocates the text frame before our 64 KiB check; the
protocol cap is enforced immediately before parsing/handling.
