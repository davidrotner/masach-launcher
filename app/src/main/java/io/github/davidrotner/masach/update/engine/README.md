# R2a update coordinator (`update/engine`)

Application-scoped coordinator that connects the existing verification,
download, install and scheduling modules for SPEC R2a / QA14. It owns
per-device state and never embeds a production trust anchor or private key.

## Public API

### `UpdateCoordinator`

Constructor (inject all dependencies; tests use offline fakes):

```kotlin
UpdateCoordinator(
    trustAnchor: UpdateTrustAnchor?,              // null => fail closed (no check/download/install)
    privateDownloadsDir: File,                    // noBackupFilesDir/update-downloads
    installedProvider: () -> ObservedInstalledApp,// live InstalledAppIdentity + InstalledUpdateIdentity (APK SHA-256)
    archiveInspector: ApkArchiveInspector,        // AndroidApkArchiveInspector in production
    store: UpdateStateStore,                      // SharedPreferencesUpdateStateStore
    installGateway: UpdateInstallGateway,         // UserConfirmedUpdateInstaller in production
    transport: UpdateHttpTransport,               // UrlConnectionUpdateTransport
    deviceApi: Int,                               // Build.VERSION.SDK_INT
    fileSystem: UpdateFileSystem = DefaultUpdateFileSystem,
    sleeper: UpdateSleeper = UpdateSleeper.DEFAULT,
    downloadConfig: UpdateDownloadConfig = UpdateDownloadConfig(),
    nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    executor: Executor = single-thread daemon "masach-update-engine",
    lastInstallOutcomeProvider: () -> UpdateInstallOutcome? = { null },
)
```

Read-only observables:

- `state: StateFlow<UpdateState>` — immutable state (`UpdateState`): installed
  version/identity support, persisted mode, `checkStatus`, last successful
  check time, verified `availableUpdate` (version, size, expiry, sha256,
  display-only release notes), `downloadState` (None/InProgress/Completed/
  Failed/Cancelled), `installState` (Idle/AwaitingSystemConfirmation/
  Confirmed/Failed), typed `lastError`, `lastFailedOperation`,
  `deferredVersionName`, active operation and `trustAnchorConfigured`.
- `events: SharedFlow<UpdateEvent>` — explicit bounded event stream (`CheckStarted`,
  `CheckFinished`, `DownloadStarted`, `DownloadProgress`, `DownloadFinished`,
  `DownloadDeleted`, `UpdateDeferred`, `ModeChanged`,
  `InstallApprovalRejected`, `InstallStartRejected`, `InstallStarted`,
  `InstallSystemConfirmationPending`, `InstallConfirmed`,
  `InstallVerificationRejected`, `InstallFailed`, `InstallNotConfirmed`).
  Events contain no local paths, raw signed bytes, response bodies, tokens or
  keys. They are safe to relay to a future restricted owner-phone bridge.

Commands (except install, synchronous acceptance; work runs on the engine
executor; concurrent duplicates return `Deduplicated`):

- `checkNow(origin = TV_LOCAL)` — fixed official GitHub Releases stable-TV check.
- `downloadUpdate(origin = TV_LOCAL)` — verified metadata download + mandatory
  real APK staging validation, atomic promotion to private no-backup directory.
- `deleteDownload(origin = TV_LOCAL)` — deletes only the canonical owned
  `Masach-<version>.apk` and engine `.masach-update-*.staging.apk` temp files.
- `deferUpdate(origin = TV_LOCAL)` — persists suppression of the install prompt
  for the verified version; clears on a newer version or confirmed install.
- `cancelActiveOperation(origin = TV_LOCAL)` — cancels an active check/download
  (system install approval cannot be cancelled here).
- `retryLastOperation(origin = TV_LOCAL)` — retries failed check/download only;
  failed install returns `LocalApprovalRequired`.
- `setMode(mode, origin = TV_LOCAL)` — persists `MANUAL` / `CHECK_AND_NOTIFY` /
  `AUTO_DOWNLOAD` (default `MANUAL`).
- `approveLocalInstall(approval: LocalInstallApproval)` — the ONLY install entry;
  requires an explicit local foreground approval proof, validates expiry/live
  installed identity/final APK with the real `UpdateInstallValidator`, then
  delegates to `UpdateInstallGateway`. No origin parameter and no remote surface.
- `onInstallOutcome(outcome: UpdateInstallOutcome)` — fed by the install result
  listener; ignores stale request ids and reports success only after re-reading
  the live installed production identity matching expected version code/name/
  pinned certificate.

Origin policy:

| Origin | Allowed |
|---|---|
| `TV_LOCAL` | all non-install commands; install via `approveLocalInstall(approval)` only |
| `OWNER_PHONE` | `checkNow`, `downloadUpdate` (download request), `setMode`; all other commands rejected |
| `AUTOMATIC_SCHEDULER` | `checkNow` only when mode != MANUAL; `downloadUpdate` only when mode == AUTO_DOWNLOAD |

Mode changes cancel an in-flight `AUTOMATIC_SCHEDULER` operation disabled by the
new mode. Authentication/authorization of the future owner phone and room
isolation are NOT implemented here (2.0 hub/contracts responsibility); the
bridge must only expose the three allowed commands.

### Errors and truthful states

`UpdateFailure` maps to typed `UpdateEngineError`:
`Offline(timeout)` for network/IO failures, `Http(statusCode)`, redirect/protocol
errors, `MalformedReleaseList`, `NoStableTvRelease`, `VerificationRejected(reason)`,
`ReleaseTagMismatch`, `InsufficientSpace`, `SizeMismatch`, `Sha256Mismatch`,
`ApkRejected(InstallRejection)` (real validator hook reason preserved via atomic
capture), `ArtifactRejected`, `Storage`, install/start failures, `Cancelled`.
`MissingTrustAnchor`, `UnsupportedDeviceApi`, `InstalledIdentityRejected` and
`InstalledArtifactUnavailable` fail closed before network. A network/verification
failure never reports `UP_TO_DATE` or updates `lastSuccessfulCheckAtEpochSeconds`;
`UP_TO_DATE` is only from a verified `Current` response (or live-confirmed install
of the verified version). A previous still-valid verified update/download is
retained on a transient check failure but `checkStatus` is `FAILED` with error.

### Persistence and startup re-verification

`SharedPreferencesUpdateStateStore` (prefs `masach_update_engine`, private)
persists only: mode, last successful check epoch seconds, exact original signed
metadata and signature bytes (Base64), unsigned display release notes, deferred
version name and pending install request id/codes/name. It NEVER serializes
`VerifiedUpdateMetadata`, paths, URLs or install outcomes.

On startup:

1. Raw signed bytes (if present) are re-verified with
   `UpdateMetadataVerifier.checkLatestRelease` against the live installed
   version code/name and actual installed APK SHA-256, device API, current time
   and injected anchor. `Newer` restores available/notes; `Current` restores
   `UP_TO_DATE`; rejected/expired/tampered bytes are discarded and state becomes
   `NEEDS_CHECK` (fresh signed check required). Missing signed bytes also require
   a fresh signed check. Release notes are shown only with re-verified signed
   bytes and are never used for decisions.
2. A previously downloaded canonical APK is re-validated with the real
   `UpdateInstallValidator` (fresh hash/size/archive/signer/metadata/expiry/
   installed-version checks); tampered files are deleted and `Completed` is not
   shown. Startup cleans only `.masach-update-*.staging.apk` temp files.
3. Pending install is confirmed only when the live installed production package
   matches expected version/name/pinned cert (and expected > previous); otherwise
   it becomes `InstallState.Failed(InstalledVersionNotConfirmed)` and is never
   reported as success.

### APK verification and private paths

- Download directory: `AndroidUpdateEngine.downloadsDir(context)` =
  `noBackupFilesDir/update-downloads` (same path for downloader, validator,
  installer).
- `UpdateDownloadClient.downloadApk` requires `SignedUpdateMetadata` and a
  mandatory `UpdateApkArtifactVerifier`. Engine passes the real
  `UpdateInstallValidator.checkDownloadStagingArtifact` on the private
  `.masach-update-*.staging.apk` direct child (reverifies exact signed bytes,
  identity, time, API, size/SHA-256 and archive package/version/minSdk/cert).
  Rejection reason is captured and exposed as `ApkRejected(reason)`.
- After atomic promotion the canonical `Masach-<version>.apk` is re-validated
  with `UpdateInstallValidator.validate`; staging files are closed/deleted on
  every path. Before install approval the canonical APK is validated again with
  live installed identity/expiry, and `UserConfirmedUpdateInstaller` re-validates
  and re-verifies signed bytes before commit.
- Engine never constructs `VerifiedUpdateMetadata` from persisted fields; only
  exact signed bytes returned by the download module are persisted/reverified.
  Requests never use API-provided URLs (download module fixed endpoints).

### Android provider (`AndroidUpdateEngine`)

- `getInstance(context, trustAnchor)` — application-scoped singleton coordinator
  using real Android inspectors, `UserConfirmedUpdateInstaller`,
  `SharedPreferencesUpdateStateStore`, `UrlConnectionUpdateTransport`,
  `Build.VERSION.SDK_INT`, and install result listener registration. Call once at
  Application startup with the production anchor; null = fail closed.
- `installBackgroundRuntime(context, trustAnchor)` — gets instance and installs
  `UpdateBackgroundEngineAdapter` into `UpdateBackgroundRuntime`.
- `applyModeAndSchedule(context, mode, origin)` — persists engine mode, then
  calls `UpdateJobScheduler.applyMode(mode.toBackgroundMode())` so the separate
  scheduling store/periodic job stays in sync. Mode changes made directly on the
  coordinator do NOT update the scheduling store (UI/remote must call this or
  both layers).
- `localInstallApproval(activity)` — creates the foreground proof (main thread,
  not finishing/destroyed, window focus, production package). Call only from the
  explicit local TV approve action.
- `onForegroundLost()` — call from Activity `onStop`; forwards
  `UserConfirmedUpdateInstaller.invalidateActiveApprovalOnLeaveForeground()`.
- `downloadsDir(context)`.

### Scheduler adapter (`UpdateBackgroundEngineAdapter`)

Implements `update.scheduling.UpdateBackgroundEngine.runBackgroundUpdate` over
the same coordinator (no separate state/queue):

- waits for engine initialization (cancellation-aware), checks on any connected
  network (metered included; mode passed from request to avoid stale sync);
  dedupe/conflict returns `ALREADY_IN_PROGRESS`;
- `CHECK_NOTIFY` returns verified `UPDATE_AVAILABLE` / `UP_TO_DATE` or `FAILED`;
- `CHECK_AUTO_DOWNLOAD` calls `request.canAutoDownload(verifiedSizeBytes)` before
  download (mode + unmetered + size bounds + usable storage + reserve). If false
  returns `UPDATE_AVAILABLE` and does not download;
- returns `DOWNLOADED` only after validated completion; never opens installer or
  approval; propagates `request.cancellation` and returns `CANCELLED`; failures
  return `FAILED` (never `UP_TO_DATE`).

## Required integration (not done in this module)

1. Manifest: add `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`,
   `REQUEST_INSTALL_PACKAGES`, non-exported `UpdateInstallResultReceiver`, and
   `UpdateJobService` with `BIND_JOB_SERVICE` (see install/scheduling READMEs).
2. Application startup: create/inject the production update trust anchor
   (`UpdateTrustAnchor.fromSpkiDer(keyId, spkiDer)`) and call
   `AndroidUpdateEngine.installBackgroundRuntime(applicationContext, anchor)`
   plus `UpdateJobScheduler(context).reconcile()`. There is no production key in
   the repo yet.
3. UI (About -> Updates) is not built here: consume `state`/`events`, call
   commands, show local approval modal, call `localInstallApproval(activity)`
   only on approve, call `onForegroundLost()` in `onStop`, handle unknown-sources
   permission guide, and use `applyModeAndSchedule` for mode changes.
4. 2.0 owner phone bridge: authorize owner/room in hub/contracts then call only
   `checkNow(OWNER_PHONE)`, `downloadUpdate(OWNER_PHONE)` and
   `setMode(mode, OWNER_PHONE)`; relay safe state/events; never call
   `approveLocalInstall` or `localInstallApproval`. Per-room isolation and
   "same update state prevents duplicate TV/phone downloads" hold only when all
   entry points share the single application-scoped coordinator.

## Known gaps / limits

- No device/emulator verification: JVM fake-based tests only. Android inspectors,
  installed APK SHA-256 read, `SharedPreferencesUpdateStateStore`, receiver,
  installer permission/foreground/expiry flow, no-backup path and JobScheduler
  wiring require integration + API 28/34 device tests. Installed APK hash is
  computed from `ApplicationInfo.sourceDir` (single canonical production APK);
  split-APK or unreadable source fails closed as `InstalledArtifactUnavailable`.
- No production metadata signing/trust anchor decision; no key generation.
- Install approval TTL, single-flight and foreground-loss invalidation live in
  `UserConfirmedUpdateInstaller`; UI must wire `onForegroundLost()` and result
  listener lifecycle. Engine adds its own persisted pending-install confirmation.
- Download progress is derived by wrapping the transport (existing download
  module has no byte-progress callback); if a future client bypasses the
  injected transport, progress falls back to start/completion only. Persisted
  state cannot persist in-flight progress; after process death only completed
  downloads (re-validated) are recovered.
- Two persisted mode stores exist (`masach_update_engine` and scheduling's
  `masach_update_scheduling`); `AndroidUpdateEngine.applyModeAndSchedule` keeps
  them synced, but direct coordinator `setMode` calls (e.g. tests/other paths)
  do not update scheduling. Scheduler adapter treats `request.mode` as the
  authoritative job mode so a scheduled job still runs despite stale engine
  mode, while UI state shows engine mode.
- Owner-phone authentication/room authorization is not in engine; methods trust
  the `OWNER_PHONE` origin. A bridge that exposes install/approval to remote
  callers would violate the contract.
- Background adapter returns `CANCELLED` promptly on external cancellation; the
  coordinator operation completes cancellation/cleanup asynchronously (up to
  the network read timeout). Next job run dedupes until it finishes; startup
  temp cleanup handles process death.
- No periodic scheduler code here (existing `update/scheduling` module); this
  module only exposes the adapter/helper. UI notifications/home-only behavior,
  unmetered policy copy and work cancellation are outside this module.
