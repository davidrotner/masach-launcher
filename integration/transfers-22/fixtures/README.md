# Transfer fixtures

The integration harness writes actual server payloads from the live loopback
hub into a temporary directory and passes them to the compiled Kotlin receiver:

- `ready-png.json` / `ready-jpeg.json`: exact `ws-server.schema.json`
  `transfer.ready` frames emitted by the real hub after real sandbox-worker
  verification of synthetic PNG/JPEG payloads (>1 MiB each).
- modified copies used only for negative receiver checks: wrong room, wrong
  device, wrong receipt target, stale connection/instance, tampered digest and
  tampered size.
- interactive guest run: exact `transfer.approval_required` frame from the real
  hub, then the exact guest `transfer.ready` frame delivered after the Kotlin
  harness approves the request over real mTLS and the real hub creates/completes
  the transfer.

Fixtures contain only ephemeral local test identifiers/digests; no real
secrets, media, or production identifiers are committed. The worker verified
synthetic media is generated deterministically at test time.
