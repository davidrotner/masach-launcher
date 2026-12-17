# Personal wallpaper storage — SPEC M1/P3 hooks

Package: `io.github.davidrotner.masach.data.personalwallpaper`

This package owns the safe local storage contract for an optional personal
wallpaper that comes from a TV-approved, verified M1/M3 image or an explicit
P3 encrypted backup restore. Profile store, backup adapter and backup UI
integration are now wired through the real `StorePersonalWallpaperProfilePort`
and `PersonalWallpaperBackupConfig`; Home/M1 UI wiring remains the next step.

## Security invariants

- **Pixels only for M1/M3:** the save path accepts only bounded, already
  verified decoded pixels (`WallpaperPixels.fromVerified`, max side 4096, max
  8,294,400 pixels). It never accepts the original encoded bytes, filename, URI
  or provider metadata for the save-as-wallpaper path.
- **Orientation applied once:** `applyOrientationOnce` handles EXIF values
  1–8 before encoding. Sanitized output has no EXIF orientation; loading stored
  bytes never rotates them again. The caller passes `NORMAL` only when the
  supplied pixel grid is already upright; never pre-rotate and also pass a
  non-normal orientation.
- **Sanitized re-encode only:** `SanitizedWallpaperEncoder` receives the
  oriented pixels and outputs bare PNG/JPEG. `SanitizedImageVerifier` then
  enforces a strict allowlist: PNG only `IHDR/PLTE/tRNS/IDAT/IEND`, valid CRCs,
  exact end (no trailing bytes); JPEG only JFIF APP0 plus codec/frame/scan
  segments, rejecting all APP1–APP15 (EXIF/GPS/XMP/IPTC/ICC), COM, unknown
  markers, wrong dimensions, trailing bytes and output over 25 MiB.
- **Never retain original:** source pixel buffers are wiped after encoding; the
  original encoded backup bytes are passed only to the bounded decoder and are
  never written, copied or retained. Preview bytes are memory-only until a
  confirmed commit. Cancel, expiry, lifecycle change and post-save wipe them.
- **Private no-backup storage:** production files live only in
  `context.applicationContext.noBackupFilesDir/personal-wallpaper`, root 0700,
  files 0600, flat internally-generated names (no original name or extension).
  No external storage, MediaStore, SAF destination, cache or backup directory
  is used. Existing manifest backup/data-extraction rules already exclude all
  app storage; `noBackupFilesDir` is additionally never backed up by Android.
- **Never auto-save:** `preparePreview` and `confirmPhysically` do no disk I/O
  or profile commit. Only `saveConfirmed` writes, and only for an unexpired,
  single-use result of an explicit local physical owner confirmation bound to
  the same room, image id + sanitized digest, preview and current lifecycle.
  Owner role only; family/guest, network/automated confirmations, mismatch,
  denial, replay, expiry and lifecycle changes fail closed.
- **Crash-safe replacement with rollback:** candidate sanitized bytes are
  fsynced, a sealed `pending.v1` journal is written, then the profile port is
  asked to commit atomically. False/exception rolls back the candidate/journal
  and leaves old `state.v1` + old wallpaper file untouched. Only after a
  durable profile commit are the candidate renamed, state replaced, journal
  removed and previous/orphan managed files deleted. Startup recovery resolves
  an interrupted journal from `readCommittedSelection()`: finalize the new file
  only if that exact selection is committed, otherwise roll back to the old
  state/file. Corrupt metadata fails closed without deleting files.

## Public API

- `PersonalWallpaperController` (narrow M1/P3 facade):
  `recover()`, `cleanup()`, `preparePreview()`, `prepareRestorePreview()`,
  `readPreviewBytes()`, `cancelPreview()`, `confirmPhysically()`,
  `saveConfirmed()`, `onLifecycleChanged()`, `loadActiveForHome()`,
  `resolveForHome(bundledWallpaperId)`, `activeSelection()`,
  `exportForBackup()`. `saveConfirmed` accepts an optional atomic
  `PersonalWallpaperSelectionCommitter` used by confirmed P3 restore to commit
  profile fields + private selection in one durable profile commit.
- `PersonalWallpaperStorage` (transaction/journal/file layer):
  `recover()`, `cleanup()`, `commitSanitized()`, `loadActive()`,
  `currentSelection()`, `exportSanitizedIfChosen()`.
- `AndroidPersonalWallpaper.controller(context, profilePort, lifecycle, ...)`
  wires `AndroidBitmapSanitizedEncoder` (JPEG quality 90 by default),
  `AndroidElapsedRealtimeClock`, secure random tokens and
  `JavaPersonalWallpaperFileBackend(rootDirectory(context))`.
- `AndroidBoundedWallpaperDecoder` is the optional backup-restore decoder port
  implementation (bounded full decode + JPEG EXIF orientation read; not applied
  by the decoder; core applies it once).
- Paths/state: `state.v1` = active record; `pending.v1` = replacement journal;
  `wallpaper-<32hex>.img` = sanitized bytes; `candidate-<32hex>.part` = staged
  candidate. Metadata files are SHA-256 sealed; record ids are 32 lowercase hex.

## Exact integration hooks (for the shared-code owner)

### 1. M1 “save as wallpaper” flow (TV receiver / Home UI)

1. After M1/M3 verifies SHA-256, structure, dimensions, codecs and destination,
   obtain bounded decoded pixels and the decoded orientation. Build
   `WallpaperPixels.fromVerified(width, height, argb)` (copies the array).
2. Call `controller.preparePreview(ownerContext, imageId, pixels, orientation)`
   only from the separate owner-initiated “save as wallpaper” action. Do not
   call it from the video playback or automatic transfer path.
3. Show local preview with
   `controller.readPreviewBytes(preview, ownerContext)` (display copy of
   sanitized bytes only). Back/cancel calls
   `controller.cancelPreview(preview, ownerContext)`.
4. Physical OK on the local TV remote only creates
   `PhysicalOwnerConfirmation(confirmationId = local event id, previewId/roomId/
   lifecycleId/imageId/imageSha256 copied from the preview, source =
   PhysicalInputSource.LOCAL_PHYSICAL_OK, approved = true,
   occurredAtMonotonicMs = current monotonic time)`. Never construct this from
   a network command, phone request, automation or shared OK-handling path.
   Denial/Back simply does not save (or sends `approved = false` to be
   rejected).
5. Call `controller.confirmPhysically(preview, ownerContext, confirmation)`.
   On success call `controller.saveConfirmed(ownerContext, confirmed)`.
   Show failure from `PROFILE_COMMIT_FAILED` without claiming success; the old
   wallpaper remains. A failed confirmation is consumed; require a new preview
   and physical OK to retry.
6. `ownerContext = PersonalWallpaperOwnerContext(roomId, lifecycleId,
   PersonalWallpaperRole.OWNER)`. `imageId` is an opaque stable id of the M1
   item (`[A-Za-z0-9][A-Za-z0-9._:-]{0,127}`).

### 2. Lifecycle provider (Home / remote runtime)

Implement `PersonalWallpaperLifecycleProvider.current()` returning the active
room's `PersonalWallpaperLifecycle(roomId, lifecycleId, active)` or `null`.
`lifecycleId` must be a monotonically changing, never-reused opaque id for each
room/app foreground/foreground-stop/logout/M1 receiver session/room switch; set
`active = false` (or null) whenever the room/session/lifecycle is not live.
Call `controller.onLifecycleChanged()` immediately at every transition so
in-memory preview bytes are wiped at once (every API call also revalidates
against the provider). A confirmation made before a change cannot save after
it; an old preview cannot be read/confirmed in a new room/lifecycle.

### 3. Profile commit port (profile owner; shared profile currently has no field)

Implement `PersonalWallpaperProfilePort`:

```kotlin
override fun commitWallpaperSelection(
    transactionId: String,
    expectedCurrent: PersonalWallpaperSelection?,
    next: PersonalWallpaperSelection,
): Boolean
override fun readCommittedSelection(): PersonalWallpaperSelection?
```

- `commitWallpaperSelection` must atomically compare-and-swap the profile's
  personal-wallpaper selection (`id` + `sha256`) together with the local profile
  write in one durable commit (for example a future `ProfileSnapshot` field or
  an atomic sidecar pref committed in the same `SharedPreferences.commit()`).
  Preserve history/secrets/unrelated prefs; return `true` only after durability;
  return `false` or throw without mutating anything when the current selection
  differs / profile storage is unreadable / commit fails. It must not perform
  network/pairing work.
- `readCommittedSelection` must be side-effect-free and return the exact
  durably committed selection. Crash recovery trusts it to decide finalize vs
  rollback: if it returns `next.selection()` the staged sanitized file is
  finalized; otherwise the candidate is deleted and the previous state/file is
  preserved.
- Implemented: `Settings.personalWallpaperProfilePort()` returns
  `StorePersonalWallpaperProfilePort`, backed by `ProfileStore`. The selection
  lives in the local versioned profile document as an optional
  `personalWallpaperSelection` sealed alongside the existing profile fields;
  legacy profile JSON without that key decodes as `null`.
- The selection is deliberately NOT part of `ProfileSnapshot`, remote 2.1
  wire fields or remote baseline/receipt payloads. Remote profile edit/copy
  preserves the private selection and cannot read, clear or expose it. Each
  selection/combined restore commit preserves `recent`, secrets, remote
  revision/baseline and the durable remote applied receipt; CAS mismatch or
  storage failure leaves all previous values untouched.
- `Settings.personalWallpaperSelection` is a side-effect-free read for Home/UI;
  corrupt/unreadable profile storage fails closed (`null` for Home, exception
  for recovery port so storage reports unavailable).
- Store at most one active `PersonalWallpaperSelection`; `transactionId` is a
  random 32-hex id useful for diagnostics/idempotence if needed.

### 4. Home rendering hook

On a background/IO dispatcher at Home startup call `controller.recover()` once,
then `controller.resolveForHome(settings.wallpaperId)` (or
`loadActiveForHome()`):

- `Personal(wallpaper)` → decode `wallpaper.sanitizedBytes` with a bounded
  decoder; dimensions are `record.width`/`record.height`. Do **not** apply EXIF
  orientation (none exists) and do not cache/store the original.
- `Bundled(wallpaperId)` (no active personal wallpaper or profile no longer
  selects the record) → show the bundled `Settings.wallpaperId`; clear any
  personal wallpaper cache.
- `BundledFallback(wallpaperId, failure)` → fall back honestly to the bundled
  wallpaper and surface the failure state; do not read the file directly or
  ignore corruption.
- Use a single controller instance per app process created with
  `AndroidPersonalWallpaper.controller(context, settings.personalWallpaperProfilePort(), lifecycle)`
  so the in-memory preview/confirmation map is shared. Call
  `onLifecycleChanged()` from the Home/remote lifecycle observer, and pass the
  same controller + owner context + `AndroidBoundedWallpaperDecoder` +
  `AndroidElapsedRealtimeClock` to `BackupScreen(personalWallpaperConfig = ...)`.

### 5. Optional encrypted backup export hook

Implemented in `ProfileBackupAdapter.exportDocument/exportEncrypted` and
`BackupFlowController`/`BackupScreen`. Export is default-off; the menu toggle
(`Up`/`Down`) is the explicit owner opt-in for that export only. The adapter
calls `PersonalWallpaperExportSource` only when `includePersonalWallpaper =
true`; results: `Exported(sanitizedBytes)` (copy of the active sanitized file,
never an original upload), `Absent`, `Rejected(failure)`. Active selection with
no available controller/export source fails closed. Returned bytes are put in
`BackupProfile.personalWallpaper` and wiped after encryption/gateway return;
`exportEncrypted` also wipes its document copy in `finally`.

### 6. Optional encrypted backup restore hook

Implemented through `PersonalWallpaperBackupConfig` on
`ProfileBackupAdapter.previewDocument/previewEncrypted/applyImport` and
`BackupFlowController`/`BackupScreen`:

1. Decrypted bytes stay memory-only; the flow wipes the raw document in
   `finally`. `previewDocument` without a config still fails closed as
   `UnsupportedPersonalWallpaper`.
2. With a config, bounded sanitized preview metadata
   (`personalWallpaperPreview`, never bytes) and `PERSONAL_WALLPAPER` diff are
   returned after `controller.prepareRestorePreview(...)`.
3. `BackupFlowController` creates the `PhysicalOwnerConfirmation` with
   `LOCAL_PHYSICAL_OK` only from the explicit local Apply OK path. `applyImport`
   rechecks profile/selection baselines, requires that confirmation, and calls
   `saveConfirmed` with a `PersonalWallpaperSelectionCommitter` that atomically
   writes target profile snapshot + next selection in one profile commit.
   Commit false/throw rolls back candidate/journal and leaves old profile,
   selection, state and wallpaper files intact; stale preview/selection fails
   before any write. Cancel/Back/dispose cancels the controller preview and
   wipes memory-only bytes. Profile-only restore preserves the existing private
   selection. Restore never pairs a phone and never auto-saves.

### 7. Android wiring

```kotlin
val controller = AndroidPersonalWallpaper.controller(
    context = appContext,
    profilePort = settings.personalWallpaperProfilePort(),
    lifecycle = myLifecycleProvider,
)
```

Use `AndroidPersonalWallpaper.rootDirectory(context)` for inspection/cleanup;
it is `noBackupFilesDir/personal-wallpaper`. `AndroidElapsedRealtimeClock`
keeps preview/confirmation expiry monotonic across wall-clock changes. Preview
TTL defaults to 120 s (configurable for tests/UI).

## Storage lifecycle summary

1. Prepare preview: in-memory only, `SanitizedImageVerifier.verify` + digest.
2. Physical confirmation: validated, single-use `ConfirmedPersonalWallpaper`.
3. Save: `candidate-<tx>.part` → `pending.v1` → profile CAS commit.
   - Commit false/throws: delete candidate/journal, cleanup orphans, old state
     and old wallpaper untouched → `PROFILE_COMMIT_FAILED`.
   - Commit true: rename candidate to `wallpaper-<id>.img` → seal `state.v1` →
     delete `pending.v1` → delete previous/orphan managed wallpapers.
4. Recovery on startup/first storage operation: finalized if profile reports
   exact next selection, otherwise rolled back; corrupt journal/state fails
   closed without deleting files. Page-by-page verification on load checks
   size, SHA-256 and sanitizer allowlist again.

## Tests run in this batch

`app/src/test/java/io/github/davidrotner/masach/data/personalwallpaper/`
uses only fakes and synthetic PNG/JPEG bytes (no Gradle, device, network, keys
or real decoder):

- `PersonalWallpaperOrientationAndSanitizerTest`: all 8 orientations, bounds,
  orientation-once/no-rotate-on-load, clean PNG/JPEG acceptance, rejection of
  EXIF/GPS/text/comments/unknown chunks/trailing bytes, dirty/oversize/null
  encoder handling.
- `PersonalWallpaperControllerTest`: owner-only, physical confirmation source/
  approval/room/lifecycle/image/digest/clock binding, replay, expiry, cancel,
  lifecycle inversion before confirmation/save, failed profile rollback,
  backup restore re-encode/no-original retention, explicit backup export.
- `PersonalWallpaperStorageTest`: staged replacement, old-file cleanup,
  recovery rollback vs finalize (before commit, after commit, after rename),
  corrupt metadata/file fail-closed, profile mismatch, orphan cleanup, real
  `JavaPersonalWallpaperFileBackend` permissions/symlink/name checks and
  no-backup persistence.
- `PersonalWallpaperProfileIntegrationTest`: legacy profile decode without
  selection key, real store-port CAS, side-effect-free reads, remote 2.1
  receipt/revision/baseline preservation, remote commit preserving private
  selection, atomic combined commit/rollback, corrupt-profile fail-closed.
- `PersonalWallpaperBackupIntegrationTest`: default-off and opt-in export,
  sanitized-only bytes, copy wipe after encryption, restore preview + local
  confirmation, cancel/stale/failed-commit rollback with old files untouched,
  no GPS marker stored, decode-failure/profile-only fail-closed behavior.
- `PersonalWallpaperBackupFlowTest` and updated backup UI tests: menu opt-in
  toggle default off, export document wipe, restore preview/cancel/explicit
  apply end-to-end with real controller+store port fakes.

## Remaining verification gates

- Verified through direct Kotlin 2.0.21/JDK 21 compile + JUnit on synthetic
  bytes/fakes only (plus existing remote 2.1 profile tests): no full Gradle,
  lint, merged-manifest, Compose UI/device or Android Bitmap/Exif runtime test.
- No device/API 28/34 verification of `AndroidBitmapSanitizedEncoder` output
  marker layout (JFIF APP0/size), `AndroidBoundedWallpaperDecoder` real
  BitmapFactory/ExifInterface behavior, `noBackupFilesDir` physical permissions,
  fsync/atomic-rename crash behavior, or Compose preview/confirmation UI.
- HomeScreen/M1 receiver/remote socket wiring is intentionally still next:
  create single process controller, call `resolveForHome(settings.wallpaperId)`,
  reload after restore, call `onLifecycleChanged()`, pass shared
  `PersonalWallpaperBackupConfig` to `BackupScreen`.
- No real M1 transfer receiver or device QA07/QA12 verification.
