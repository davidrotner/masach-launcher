# Personal wallpaper Home + M1 UI integration

Package: `io.github.davidrotner.masach.ui.personalwallpaper`

This package bridges the existing private storage/controller in
`data.personalwallpaper` to Home rendering, bundled selection, the shared
`BackupScreen` personal-wallpaper config and the M1 save-as-wallpaper action.

## Home integration (minimal hooks in `ui/HomeScreen.kt`)

- One process/Home-scoped controller is created with
  `AndroidPersonalWallpaper.controller(context, settings.personalWallpaperProfilePort(), personalLifecycle)`.
  The same controller and `HomePersonalWallpaperLifecycle` owner context are
  passed to `BackupScreen(personalWallpaperConfig = personalBackupConfig)`.
- Lifecycle identity is derived from paired/room identity (`room-<hash>` or
  `local-home`) and a fresh monotonic `lifecycleId` per resume/pause/stop,
  room/identity change or M1 receiver-session transition. Every transition calls
  `controller.onLifecycleChanged()` immediately and clears any M1 preview UI.
- `recover()` runs once on `Dispatchers.IO` before the first resolution.
  `resolveForHome(settings.wallpaperId)` then loads on `Dispatchers.IO`:
  - `Personal` -> bounded sanitized-bytes decode off-main (exact dimensions,
    no EXIF rotation, bytes wiped in `finally`) and exactly one decoded Home
    bitmap kept; replacing it recycles the previous bitmap.
  - `Bundled` -> renders the bundled wallpaper and releases any personal bitmap.
  - `BundledFallback` -> renders bundled wallpaper plus a persistent truthful
    error notice; never reads private files directly.
- Reload is requested after backup restore, remote profile change and M1 save.
  Selecting any bundled wallpaper atomically stores the bundled id and clears
  the private selection via `selectBundledWallpaper`, then discards stale
  uncommitted private files and reloads.

## M1 save-as-wallpaper flow

- Only a verified displayed owner image (`ROOM_OWNER`, never `GUEST_SHARE`) can
  produce a `PersonalWallpaperM1Source` bound to transfer id, generation,
  dimensions and owner lifecycle.
- Physical OK on the displayed image opens a separate local preview. The
  preview uses only sanitized bytes from `controller.preparePreview` and
  `readPreviewBytes`; the original transfer temp file was already deleted by
  the receiver.
- The preview starts on `CANCEL`. `handlePersonalWallpaperM1Key` requires a
  fresh physical OK keydown after the opening key was released, ignores
  repeats/long-press, and only confirms when `SAVE` was explicitly selected.
  Repeated keys, guest role, remote/network sources, stale transfer generation
  and lifecycle changes are rejected. `confirmLocalPhysicalWallpaper` is the
  only constructor of `LOCAL_PHYSICAL_OK` and is called only from Home's
  physical-key path; save uses `controller.saveConfirmed` on IO and reports
  `PROFILE_COMMIT_FAILED`/other failures truthfully without claiming success.
- Back cancels the preview without stopping the displayed image; Back on the
  image still stops the transfer; every preview bitmap and controller preview
  bytes are released on cancel, save result, failure, source/lifecycle change
  and disposal.

## Screenshot / remote privacy

- `RemoteHomeUiInput.personalWallpaperPreviewActive` and
  `privateWallpaperVisible` feed the existing `resolveRemoteHomeState` Home
  eligibility gate. Local preview/progress is `Modal` reason
  `PersonalWallpaperPreview`, which blocks remote commands and capture. A
  decoded (or still-resolving) private wallpaper background keeps idle Home
  `Active` so owner/family navigation, nickname typing and `openApp` still
  work, but sets `RemoteHomeState.captureEligible=false` (also during
  loading/transitions) so the runtime screenshot gates never request, prompt
  or capture it. Remote profile/copy paths receive no personal bytes, digest,
  selection or image id (only the local boolean/modal state).

## Tests

`app/src/test/java/io/github/davidrotner/masach/ui/personalwallpaper/`:
- `PersonalWallpaperHomeIntegrationTest`: loader personal decode/byte wipe,
  failure fallback with bundled id, release/recycle bounds, corrupt state
  fallback, bundled reselection atomic CAS + secret/recent preservation +
  discard, lifecycle identity rotation, screenshot eligibility gate, Home
  source wiring.
- `PersonalWallpaperM1Test`: owner-only source validation/stale generation,
  default-cancel/fresh-release/repeat-safe key reducer, network/automated/
  guest rejection, single-use replay rejection and lifecycle stale save
  rejection against the real controller with fakes.

Verified with focused direct Kotlin 2.0.21/JUnit + full app main compile
(no Gradle, devices, network or secrets).
