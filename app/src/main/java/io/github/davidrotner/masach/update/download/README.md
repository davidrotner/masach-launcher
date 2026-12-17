# R2a Android update download and install gate

This directory implements the HTTPS download half of SPEC R2a without editing
`update/verification`. The install package implements the local validation and
user-confirmed system installer flow. Both are JVM-testable with injected
fakes and ephemeral signatures; Android-specific wiring is isolated in
`UpdateHttpTransport` and `AndroidApkInspectors`.

## Public integration API (migration from pre-review code)

- `SignedUpdateMetadata(metadataBytes, signatureBytes)`
  - Holds private copies of the exact signed JSON bytes and detached signature
    and returns fresh copies from `metadataBytes()` / `signatureBytes()`.
  - Never construct a bare `VerifiedUpdateMetadata` at a trust boundary: pass
    this object from check -> download -> install.
- `InstalledUpdateIdentity(versionCode, versionName, artifactSha256)`
  - Real installed identity for checks and downloads. Requires a positive
    contract version code, stable `X.Y.Z` version name and lowercase 64-hex
    installed APK SHA-256. There is no zero/placeholder overload.
- `UpdateDownloadClient(trustAnchor, transport, fileSystem, sleeper, config, clockEpochSeconds)`
  - `checkForUpdate(installed: InstalledUpdateIdentity, deviceApi, nowEpochSeconds, cancellation): UpdateCheckResult`
    - Calls `UpdateMetadataVerifier.checkLatestRelease` with the real code,
      version name and installed artifact SHA-256 (never a fake code 0).
    - `Available(metadata, releaseNotes, signedMetadata)` / `Current(metadata, signedMetadata)`
      carry the exact verified signed bytes; `Rejected(failure)` carries no
      partial metadata; `Cancelled` is separate.
  - `downloadApk(signedMetadata, directory, installed, deviceApi, apkVerifier, nowEpochSeconds, cancellation): UpdateDownloadResult`
    - Re-verifies `signedMetadata` against the configured anchor and installed
      identity/time/API before any network or file work, and again with the
      current injected clock immediately before atomic promotion.
    - Streams into a private owner-only temp file named
      `.masach-update-*.staging.apk` (the `.apk` suffix keeps it compatible
      with Android archive parsing), enforces exact size and SHA-256, invokes
      the mandatory `UpdateApkArtifactVerifier`, then promotes atomically to
      `Masach-<versionName>.apk`.
    - `Completed(file, metadata, signedMetadata, sizeBytes, sha256)`.
    - `apkVerifier.verify(apkFile, metadata, signedMetadata)` has no default
      and there is no accepting compatibility verifier; callers must supply a
      real archive verifier (for example
      `UpdateInstallValidator.checkDownloadStagingArtifact`).
  - `cleanupTemporaryFiles(directory)` removes only
    `.masach-update-*.staging.apk` files owned by this client.
- `UpdateEndpoints` — fixed official URLs, bounds and public
  `DOWNLOAD_TEMP_PREFIX` / `DOWNLOAD_TEMP_SUFFIX`
  (`.masach-update-*.staging.apk`).
- `UpdateHttpTransport` / `UpdateHttpRequest` / `UpdateHttpResponse` —
  replaceable transport; default `HttpsURLConnection` uses platform TLS,
  manual redirect validation, no credentials/cookies/cache and configured
  timeouts.
- `UpdateFileSystem` / `DefaultUpdateFileSystem` — owner-only private temp
  files, `ATOMIC_MOVE` with `REPLACE_EXISTING`.
- `UpdateInstallValidator(privateDownloadsDir, trustAnchor, archiveInspector)`
  - `validate(apkFile, signedMetadata, installed, deviceApi, nowEpochSeconds): InstallValidationResult`
    - Re-verifies signed bytes with the trust anchor and actual installed
      app identity/signers/time/API.
    - Requires the source file to have the exact canonical private basename
      `Masach-<versionName>.apk` inside the private root (no symlinks, no
      arbitrary names/subdirectories).
    - Copies exact bytes to a private owner-only staging file named
      `.masach-install-*.apk` and hashes while copying; enforces size/SHA-256.
    - Runs `ApkArchiveInspector` (Android `PackageManager.getPackageArchiveInfo`
      on API 28-34) on that staging `.apk` file and validates package,
      versionCode, versionName, minSdk and pinned production certificate
      against metadata and the installed app.
    - `Valid(ValidatedApk(sourceApkFile, stagingApkFile, signedMetadata, metadata, ...))`
      owns the staging file; callers must `close()` it. Rejections delete the
      staging file.
- `UpdateInstallValidator.checkDownloadStagingArtifact(apkFile, signedMetadata, installed, deviceApi, nowEpochSeconds): StagingArtifactCheck`
  - Public hook for the downloader's private `.masach-update-*.staging.apk`
    file. Re-verifies signed metadata and installed identity/time/API, requires
    the private staging basename directly in the download root, checks exact
    size/SHA-256 and runs the archive inspector on the same `.apk` staging file
    (package, versionCode, versionName, minSdk, pinned certificate). Returns
    `Accepted` or `Rejected(reason)` and never deletes the downloader's file.
- `UserConfirmedUpdateInstaller(context, trustAnchor, privateDownloadsDir, archiveInspector, installedInspector, executor, clockMs)`
  - Requires the configured `UpdateTrustAnchor` and `SignedUpdateMetadata`.
  - `startApprovedInstall(activity, apkFile, signedMetadata)` enforces main
    thread, production package, API range, foreground/focus and unknown-sources
    permission; enforces a single unexpired pending request (10-minute local
    approval expiry, expired recovery), clears only matching request state,
    and catches executor rejection as a terminal failure.
  - Re-validates off the main thread, copies from the private staging file
    into the system session while re-hashing, then immediately before
    `session.commit` re-verifies signed metadata with fresh installed
    identity/current time/API and rechecks permission, matching pending state,
    expiry and in-process approval validity. Uncommitted sessions are
    abandoned on every failure/cancel/superseded path; terminal outcome is
    delivered once.
  - `invalidateActiveApprovalOnLeaveForeground()` must be called from the
    foreground Activity `onStop`; it cancels only pre-commit approvals and
    clears only the matching pending request.
- `UpdateInstallResultReceiver` — non-exported status receiver. Uses
  `goAsync()` and a worker executor so inspection/state work is offloaded,
  launches the confirmation intent on the main thread, ignores stale/expired
  callbacks, clears only matching state and delivers one terminal outcome.

## Verifier contract notes (no verifier edits in this package)

1. `checkLatestRelease` now covers fully verified `Newer`/`Current` with real
   installed code/name/hash; the client no longer uses an `installedVersionCode = 0`
   workaround. `verify` remains the strict newer-only install path.
2. The verifier checks the canonical URL for `versionName` but does not bind
   the metadata to the selected release tag; the client rejects a selected-tag
   mismatch as `ReleaseTagMismatch`.
3. Discovery via the GitHub releases list remains unsigned display input; only
   signed metadata is trusted. Only the first 100 releases are inspected and
   GitHub API rate limits surface as failures, never as up-to-date.
4. Default transport uses platform HTTPS with redirect host allowlisting; no
   DNS/certificate pinning beyond platform TLS.
5. Callers must persist the exact `SignedUpdateMetadata` bytes across process
   boundaries and re-verify; never persist/deserialize only
   `VerifiedUpdateMetadata`.
6. The private download directory must be app-private (for example
   `context.noBackupFilesDir/update-downloads`). Production trust anchor
   injection and the manifest permission/receiver wiring remain integration
   tasks documented in `UpdateInstallIntegration`.
