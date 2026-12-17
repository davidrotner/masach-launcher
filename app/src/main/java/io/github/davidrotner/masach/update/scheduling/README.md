# R2a Android background update scheduling (API 28-34)

This package implements the background half of SPEC R2a:

- one daily best-effort `JobScheduler` periodic job (no Play Services, WorkManager,
  AlarmManager, WakeLock, foreground service or forced/explicit launch);
- three per-device modes matching the v1 contract wire values:
  `manual` (default), `check_notify`, `check_auto_download`;
- manual mode persists the opt-out and always cancels the job ID;
- the job requires any connected network (`JobInfo.NETWORK_TYPE_ANY`), never an
  unmetered-only constraint, so checks/notifications still run on metered
  networks;
- automatic download is gated after verification by
  `UpdateBackgroundRequest.canAutoDownload(size)` (only `check_auto_download`,
  only unmetered, size within contract bounds, usable private storage >= APK
  size + free-space reserve);
- cancellation (`onStopJob`), opt-out while running, reconnect, executor
  rejection, process recreation and idempotent schedule changes are handled;
- no install, package-installer session or local/remote approval is ever opened.

## Public API (JVM-testable)

- `UpdateBackgroundMode` (`MANUAL`/`manual`, `CHECK_NOTIFY`/`check_notify`,
  `CHECK_AUTO_DOWNLOAD`/`check_auto_download`) with `schedulesDailyCheck` and
  `fromWireValue`.
- `UpdateBackgroundPolicy`:
  - constants `MIN_SUPPORTED_API = 28`, `MAX_SUPPORTED_API = 34`,
    `DAILY_JOB_ID`, `DAILY_INTERVAL_MS` (24h), `DAILY_FLEX_MS` (6h) and
    `DAILY_JOB_SPEC` (single job, connected network);
  - `isSupportedApi(api)`;
  - `dispatch(mode, conditions, cancellation)` returning
    `Skipped(MANUAL|OFFLINE)` or `Run(UpdateBackgroundRequest)`;
  - `shouldRetryAfterSystemStop(mode)` (`false` for manual, `true` otherwise).
- `UpdateBackgroundRequest`: `mode`, `connectivity`, `usableDownloadBytes`,
  `freeSpaceReserveBytes`, `cancellation`, `allowAutoDownload`, and
  `canAutoDownload(updateSizeBytes)`.
- `UpdateBackgroundEngine` (narrow `fun interface`):
  `runBackgroundUpdate(request): UpdateBackgroundOutcome`.
  `UpdateBackgroundEngine.DISABLED` is the safe default and performs no work.
- `UpdateBackgroundRuntime`: `installEngine(engine)`, `currentEngine()`,
  `resetToDisabled()`. Until a real engine is installed the background service
  returns `DISABLED` without network, storage or UI side effects.
- `UpdateBackgroundJobSession`: pure lifecycle around one engine call.
  `start(...)` dispatches/executes on an injected `Executor` and delivers the
  outcome once only if not stopped; `stop()` cancels the request token and
  suppresses the completion callback.
- `UpdateScheduleController` + `UpdateScheduleStore` + `UpdateJobSchedulerPort`:
  idempotent mode persistence, job reconciliation and cancellation.
- `UpdateJobScheduler(context)`: Android facade exposing `currentMode()`,
  `applyMode(mode)`, `reconcile()` and `disableAutomaticUpdates()`.

### Engine contract (when the update engine lands)

The engine implementation passed to `UpdateBackgroundRuntime.installEngine`
must:

1. Use the existing `UpdateDownloadClient`/verification flow and the update
   store; check on any connected network (metered included) and never report
   "up to date" without a verified response.
2. Deduplicate against manual checks, UI downloads and future 2.0 phone
   requests (single-flight), returning `ALREADY_IN_PROGRESS` while another
   check/download is active. The scheduler intentionally keeps no duplicate
   work queue of its own.
3. For `CHECK_NOTIFY`, write check state and surface notification in Home only
   (no activity/screen interruption); return `UPDATE_AVAILABLE`, `UP_TO_DATE`,
   `FAILED` or `CANCELLED`.
4. For `CHECK_AUTO_DOWNLOAD`, still check on metered networks, then call
   `request.canAutoDownload(metadata.sizeBytes)` before any download. If false,
   keep the verified check result (`UPDATE_AVAILABLE`) and do not download.
   If true, download through the existing engine into the private
   `UpdateInstallPolicy.defaultDownloadsDir(...)` directory and return
   `DOWNLOADED` only after verification succeeds. Never install or request
   approval; installation remains a separate foreground TV flow.
5. Poll `request.cancellation` at request, retry, stream and commit
   boundaries, and pass it to `UpdateDownloadClient`.
6. Keep the mode in `UpdateScheduleStore` in sync with the engine's persisted
   `autoUpdate.mode`; on any UI/remote mode change call
   `UpdateJobScheduler(context).applyMode(mode)` (after engine state is saved).
7. If the in-tree `update.engine` package is wired instead, implement
   `UpdateBackgroundEngine` as a thin adapter over its coordinator
   state/events (mapping `UpdateMode` `manual` / `check_notify` /
   `auto_download` to the three scheduling modes, waiting for initialized
   state, treating deduplicated command results as `ALREADY_IN_PROGRESS`,
   gating `downloadUpdate(AUTOMATIC_SCHEDULER)` with
   `request.canAutoDownload(state.availableUpdate.sizeBytes)`, and observing
   terminal check/download events). The coordinator currently authorizes
   cancellation from `TV_LOCAL` only, so background cancellation must be
   supported by the engine adapter before relying on mid-download opt-out;
   this scheduling layer never bypasses engine authorization or approval.

## Android integration steps (not changed by this module)

Exact manifest edits required in a separate integration task:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
```

Inside `<application>`:

```xml
<service
    android:name="io.github.davidrotner.masach.update.scheduling.UpdateJobService"
    android:permission="android.permission.BIND_JOB_SERVICE"
    android:exported="false" />
```

No boot receiver, alarm, foreground service or extra process is needed. The
job is scheduled with `setPersisted(true)`; if `RECEIVE_BOOT_COMPLETED` is not
yet present the adapter falls back safely to an in-memory/system-retained
non-persisted job (survives process death, restored by `reconcile()` at app
start). Missing `ACCESS_NETWORK_STATE` degrades to metered-only checks (never
auto-downloads); missing `INTERNET` makes engine checks fail, never report
up-to-date.

Application wiring:

1. In the application startup path (`Application.onCreate()` is required so a
   process recreated only to run `UpdateJobService` also gets the engine; if no
   custom Application exists, add one and reference it with
   `android:name` on `<application>`):
   - `UpdateBackgroundRuntime.installEngine(realEngine)`
   - `UpdateJobScheduler(this).reconcile()`
2. From the About -> Updates mode selector (and future 2.0 remote mode
   command), after persisting engine state call
   `UpdateJobScheduler(context).applyMode(mode)`. Manual is default; explicit
   opt-out can also call `disableAutomaticUpdates()`.
3. Keep "בדוק עכשיו", download, "התקן עכשיו" and approval in the foreground
   engine/UI; this package only schedules background checks and never installs.
4. If background checks use API 33+ notifications, handle
   `POST_NOTIFICATIONS` in the notification/UI integration (not needed by the
   scheduler itself; it posts no notifications).

## Offline test coverage and limitations

JVM tests cover policy/wire values, metered checks not being suppressed,
auto-download gating (unmetered + storage + reserve + max size), disabled
default, schedule idempotence/opt-out/stale-job reconciliation, cancellation
and stop suppression, executor rejection, re-entrant starts and process
recreation state. Android `JobScheduler`/`JobService`/`ConnectivityManager`
adapters cannot be exercised on plain JVM without Robolectric/instrumentation;
they require device/manifest integration and later QA14 device evidence.
No network, ADB, install or approval path is present in this package.
