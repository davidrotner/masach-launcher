# R2a update runtime wiring (`update/runtime`)

Application/process integration for the existing `update/engine`,
`update/install` and `update/scheduling` modules. It contains no update
verification/download/install policy of its own.

## Startup wiring

`MasachApplication.onCreate()` calls `UpdateRuntimeBootstrap.start(this)` and
exposes the singleton coordinator as the public property
`MasachApplication.updateEngine` for the future About -> Updates host:

```kotlin
val app = activity.application as MasachApplication
val coordinator = app.updateEngine // state/events/commands used by UpdatesBinding
```

Bootstrap performs:

1. Loads the owner-approved metadata trust anchor from the dedicated packaged
   asset (see below). Missing or invalid -> `null`.
2. `AndroidUpdateEngine.installBackgroundRuntime(appContext, trustAnchor)`:
   creates/reuses the single process-wide `UpdateCoordinator`, registers the
   install-result listener and installs `UpdateBackgroundEngineAdapter` into
   `UpdateBackgroundRuntime` for `UpdateJobService`. All installed-APK
   inspection/hashing/initialization runs on the coordinator's background
   executor, not the main thread.
3. Starts `UpdateRuntimeNotifier` on a daemon `Dispatchers.Default` scope.
4. Calls `UpdateJobScheduler(appContext).reconcile()` from the persisted
   scheduling mode. Fresh installs are `manual` (default), so reconcile cancels
   any stale job and performs no network work.

Notification/reconcile failures are contained so Home remains functional
offline.

## Supplying the approved metadata trust anchor

There is intentionally **no** production key in the repository and no code
fallback. The approved public key must be supplied as a dedicated packaged
asset at:

```
app/src/main/assets/update/metadata-trust-anchor.txt
```

Exact format: ASCII, at most 8192 bytes, exactly two lines in either order,
no blank/comment/unknown/duplicate lines:

```
keyId=<approved key id>
spkiDerBase64=<Base64 of the approved RSA public key X.509 SPKI DER>
```

Generate only the Base64 of the approved **public** key (for example, from the
approved public PEM outside the repo):

```sh
openssl pkey -pubin -in update-metadata-public.pem -outform DER | base64 -w0
```

Requirements enforced by `UpdateTrustAnchor`: `keyId` matches
`^[a-z0-9][a-z0-9-]{0,31}$`, RSA 2048..8192 bits, odd exponent >= 3, DER <=
4096 bytes. Never package a private key or metadata signing secret. Key
rotation requires a new app build with the new approved asset; signed metadata
cannot replace the anchor itself.

Until the asset is added, `UpdateRuntimeTrustAnchor.load()` returns `null`, the
engine reports `trustAnchorConfigured=false`, and every check/download/install
fails closed before any network request (including the background scheduler
path). `MasachApplication` and Home still start and work offline.

## Manifest (main)

- Permissions: `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`,
  `REQUEST_INSTALL_PACKAGES`, `POST_NOTIFICATIONS` (only declared; runtime
  permission is requested by the foreground Updates UI, never by this package).
- `android:name=".MasachApplication"`, `android:usesCleartextTraffic="false"`.
- `UpdateInstallResultReceiver`: `android:exported="false"`; receives only
  explicit `PendingIntent` callbacks from the PackageInstaller session.
- `UpdateJobService`: `android:exported="false"` and
  `android:permission="android.permission.BIND_JOB_SERVICE"`.
- Release-only `HOME` remains solely in `app/src/release/AndroidManifest.xml`.

## Background behavior and notifications

- Manual default: no scheduled job, no network from runtime startup.
- Scheduled checks use `UpdateBackgroundPolicy`: one daily connected job
  (metered checks allowed), deduped/single-flight in the shared coordinator.
- Auto-download is gated by `UpdateBackgroundRequest.canAutoDownload(size)`:
  only `CHECK_AUTO_DOWNLOAD`, only unmetered, within APK size bounds, and
  enough private storage (`size + reserve`). Cancellation (`onStopJob`/opt-out)
  propagates to the engine.
- Notifications (`UpdateNotificationPolicy`):
  - only automatic scheduler results; TV-local/manual checks are shown by UI;
  - `manual` mode never posts; platform consent is required on every post
    (API 33+ `POST_NOTIFICATIONS` granted, app notifications enabled, channel
    not blocked); runtime never asks for permission;
  - verified automatic `UPDATE_AVAILABLE` posts "update available"; verified
    automatic completed download in auto mode posts "downloaded, ready to
    install"; failures/cancellations post nothing;
  - low-importance channel, no sound/heads-up/full-screen intent, no install
    action/button; tapping only opens the launcher Home;
  - mode->manual, delete/defer, confirmed install and verified up-to-date
    cancel the notification.
- This package never installs anything. Installation remains the explicit
  local foreground TV flow (`AndroidUpdateEngine.localInstallApproval(activity)`
  -> `approveLocalInstall`), with no remote/background install API.

## Public API

- `UpdateRuntimeTrustAnchor.load(context)` / `parse(bytes)` -> nullable
  `UpdateTrustAnchor`.
- `UpdateNotificationPolicy.decide(event, mode, notificationsAllowed)` ->
  `UpdateNotificationDecision` (`None`/`Cancel`/`Post`).
- `UpdateNotificationConsent.isAllowed(...)` / `canPost(context)`.
- `UpdateNotificationSink`, `UpdateRuntimeNotifier`.
- `UpdateRuntimeBootstrap.start(application): UpdateCoordinator`.
- `MasachApplication.updateEngine: UpdateCoordinator` (public property).

## Unresolved integration (owned by others / later work)

- About -> Updates host must bind to `MasachApplication.updateEngine` and
  implement the local approval modal, `onForegroundLost()` in `Activity.onStop`,
  notification permission request and unknown-sources settings guide per
  `ui/updates/UpdatesBinding.kt`.
- No approved metadata public key has been supplied yet; updates are disabled
  fail-closed until the asset above is added by the owner.
- No API 28/34 device evidence yet for merged manifest, JobScheduler binding,
  notification permission/channel behavior, PackageInstaller receiver or
  no-backup paths; only JVM policy/parser/notifier tests and isolated build
  checks apply.
