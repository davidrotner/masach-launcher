# Android TV 2.1 profile commit integration

This package implements the TV side of `contracts/PROFILE-2.1.md` §2:
authenticated owner remote profile edit/reorder and target-side destination
copy commit, using only existing `profile.commit` / `profile.result` v1 frames.

## Contract alignment

- `ProfileContract` / `ProfileModels.kt`: strict owner ETag
  `"masach-profile-v1:<revision>:owner"`, 5 s commit expiry, 10 min duplicate
  window, closed rejection codes and schema/field validation.
- `SocketWireParser` parses `profile.commit`; `SocketMessages.profileResultJson`
  and `TvSocketClient.acknowledgeProfile` build/send exact `profile.result`
  fixtures. `SocketMessages.helloJson` emits optional
  `capabilities.profile.atomicCommit: true` only when enabled; the Android
  runtime advertises it. Old 2.0 hello fixtures still match because the model
  default is false/omitted. `HelloAck.profileAtomicCommit` parses the optional
  hub capability (`profileAtomicCommit: true`) while remaining compatible with
  older hubs.
- `TvDeviceState.profileLocked` is serialized only when true (the existing hub
  optional-state extension) and is derived from Home reorder state. State always
  reports the durable `profileRevision`; after an applied commit the coordinator
  sends `profile.result` and immediately publishes a state with the new
  revision.
- The final contract has **no separate physical approval modal** for profile
  commits: §2.4 requires atomic TV validation/application. Existing physical-only
  local approvals remain unchanged (pairing/guest link/update/restore/backup);
  while any local approval modal is open `profile.commit` is rejected with
  `approval_modal_active`, network commands are blocked, and physical OK/Back
  cannot approve a profile commit because none is pending.

## Atomic application, drift and normalization

- `RemoteProfileMapper` maps the wire fields into local `ProfileSnapshot`:
  per-tile `hiddenPackages` and `roomName` are stored in the local versioned
  profile, order entries missing from the installed catalog are retained, and
  `selectionMode=selected` visible packages are `order - hidden`.
- The five bundled local wallpapers differ from the contract's open
  `wallpaperId` pattern. Known IDs map directly; `"default"` or an unknown ID
  maps to a renderable local ID while the exact value is kept in
  `remoteWallpaperId`. Contract nicknames are normalized with
  `HebrewDate.cleanNickname` (trim, <=32 code points, no controls).
- `ProfileStore.applyRemoteProfile` runs under the same lock as local edits,
  validates the proposed snapshot, rechecks `expectedRevision` and local drift,
  preserves `recent` and every unrelated/private preference key, and commits
  synchronously before returning `Applied`. Failure returns no applied ack and
  changes neither snapshot nor revision.
- Local drift guard: any local profile mutation with no baseline seals the
  pre-edit snapshot as `remoteBaseline`; local mutations after a remote apply
  leave the previous baseline intact. A first commit with a null baseline is
  allowed only for the pristine default `ProfileSnapshot()`; any existing local
  edit or seeded custom profile fails closed with `revision_mismatch` instead of
  being silently overwritten. A local edit after a remote apply also rejects the
  next stale remote commit with `revision_mismatch`.
- Home refresh: `AndroidRemoteRuntime.profileChange` publishes the persisted
  snapshot only after successful persistence; `HomeScreen` collects it in
  `LaunchedEffect` and immediately updates wallpaper/order/selection/hidden/
  nickname/room state without writing settings again. Activity stop clears the
  lifecycle gate so a queued commit callback after stop is dropped without
  applying or acknowledging; a commit already persisted stays durable.

## Stable operation fingerprint and durable applied receipt

Actual durable API (for the forthcoming contract recovery decision):

- `RemoteSessionCoordinator.handleProfileCommit` computes a stable operation
  fingerprint (`expectedRevision`, `expectedEtag`, all editable profile fields)
  **excluding** `connectionId`, `targetInstanceId`, `requestId`, `issuedAt` and
  `expiresAt`.
- In-memory duplicate memory is keyed by `requestId` for 10 minutes using
  monotonic elapsed time (not wall clock).
- `RemoteProfilePort.applyRemoteProfileWithReceipt` is called atomically with
  the successful profile write. `AndroidRemoteRuntime` implements it through
  `Settings.applyRemoteProfile`, and `ProfileStore` persists one durable
  `remoteAppliedReceipt` inside the same `profile` preference JSON commit:
  `{requestId, operationFingerprint, revision, etag, completedAt}`. The
  receipt is read through `RemoteProfilePort.readDurableAppliedReceipt()`.
- Expiry uses the hub `hello.ack.serverTime` plus monotonic elapsed time
  (`monotonicMs`), so local wall-clock skew cannot reject/accept a fresh/stale
  commit; state calls use the same server-aligned timeline.
- Reconnect recovery: if a commit arrives after reconnect (or process restart)
  with the same stable operation fingerprint, even with a new `requestId`,
  `connectionId` and fresh transport timestamps, and local state still matches
  the receipt revision/baseline, the TV answers `profile.result` with
  `status:"applied"`, the incoming `requestId`, stored `revision`/`etag`, and
  `duplicate:true`, without reapplying or writing again. If local state drifted
  since the receipt, recovery is refused and normal revision checks fail
  closed. Same `requestId` with a different operation returns
  `duplicate_conflict`.
- No new WSS message was invented. The current hub does not replay the same
  operation/requestId after a dropped ack (it generates a new `prof_...` and
  wedges at 409 `profile_locked`); the contract owner should define replay or
  reconciliation using this receipt semantics (replay identical
  `expectedRevision` + editable fields after reconnect and accept the duplicate
  applied result revision/etag). The receipt currently stores the latest
  applied operation only; rejected outcomes remain in in-memory duplicate
  memory.

## Copy boundary (P4)

- Copy preview/merge and permission checks stay at the hub. The target TV
  receives only the final editable profile in `profile.commit` (no source
  device id, source room name, secrets, history, pairing, grants or usage).
  `ProfileCommit.toString()` redacts profile contents.
- Applying the proposed fields preserves target-only packages at the end in
  their relative order, preserves their hidden state when present in `hidden`,
  never adds/installs/removes packages, and keeps target private defaults
  (`nickname`, `roomName`, `wallpaperId`, motion, selection) when the hub did not
  select them for copy. No package manager/install code exists on this path.
