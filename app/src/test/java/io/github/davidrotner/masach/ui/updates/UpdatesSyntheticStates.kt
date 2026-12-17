package io.github.davidrotner.masach.ui.updates

internal fun syntheticAvailableUpdate(
    versionName: String = "1.2.0",
    versionCode: Long = 3L,
    sizeBytes: Long = 2_120_000L,
    releaseNotes: String? = "תיקוני יציבות\n<b>טקסט גולמי</b> & ללא פרשנות HTML",
    sha256: String = "a".repeat(64),
): UpdatesAvailableUpdate = UpdatesAvailableUpdate(
    versionName = versionName,
    versionCode = versionCode,
    sizeBytes = sizeBytes,
    minApi = 28,
    expiresAt = "2027-01-15T00:00:00Z",
    releaseNotes = releaseNotes,
    sha256 = sha256,
)

internal fun syntheticSnapshot(
    initialized: Boolean = true,
    installedVersionName: String? = "1.1.0",
    installedVersionCode: Long? = 2L,
    installedIdentitySupported: Boolean = true,
    trustAnchorConfigured: Boolean = true,
    checkStatus: UpdatesCheckStatus = UpdatesCheckStatus.NEVER_CHECKED,
    lastSuccessfulCheckAtEpochSeconds: Long? = 1_797_424_496L,
    availableUpdate: UpdatesAvailableUpdate? = null,
    downloadState: UpdatesDownloadState = UpdatesDownloadState.None,
    installState: UpdatesInstallState = UpdatesInstallState.Idle,
    lastFailure: UpdatesFailure? = null,
    lastFailedOperation: UpdatesOperationKind? = null,
    deferredVersionName: String? = null,
    activeOperation: UpdatesActiveOperation? = null,
    mode: UpdatesMode = UpdatesMode.MANUAL,
    permissions: UpdatesPermissions = UpdatesPermissions(),
    runtimeAvailable: Boolean = true,
): UpdatesSnapshot = UpdatesSnapshot(
    initialized = initialized,
    installedVersionName = installedVersionName,
    installedVersionCode = installedVersionCode,
    installedIdentitySupported = installedIdentitySupported,
    trustAnchorConfigured = trustAnchorConfigured,
    checkStatus = checkStatus,
    lastSuccessfulCheckAtEpochSeconds = lastSuccessfulCheckAtEpochSeconds,
    availableUpdate = availableUpdate,
    downloadState = downloadState,
    installState = installState,
    lastFailure = lastFailure,
    lastFailedOperation = lastFailedOperation,
    deferredVersionName = deferredVersionName,
    activeOperation = activeOperation,
    mode = mode,
    permissions = permissions,
    runtimeAvailable = runtimeAvailable,
)

internal fun syntheticAvailableSnapshot(
    update: UpdatesAvailableUpdate = syntheticAvailableUpdate(),
    downloadState: UpdatesDownloadState = UpdatesDownloadState.None,
    installState: UpdatesInstallState = UpdatesInstallState.Idle,
    lastFailedOperation: UpdatesOperationKind? = null,
    lastFailure: UpdatesFailure? = null,
    activeOperation: UpdatesActiveOperation? = null,
    deferredVersionName: String? = null,
    permissions: UpdatesPermissions = UpdatesPermissions(),
    mode: UpdatesMode = UpdatesMode.MANUAL,
    runtimeAvailable: Boolean = true,
): UpdatesSnapshot = syntheticSnapshot(
    checkStatus = UpdatesCheckStatus.UPDATE_AVAILABLE,
    availableUpdate = update,
    downloadState = downloadState,
    installState = installState,
    lastFailedOperation = lastFailedOperation,
    lastFailure = lastFailure,
    activeOperation = activeOperation,
    deferredVersionName = deferredVersionName,
    permissions = permissions,
    mode = mode,
    runtimeAvailable = runtimeAvailable,
)

internal fun UpdatesUi.action(id: UpdatesActionId): UpdatesAction? =
    actions.firstOrNull { it.id == id }

internal fun UpdatesUi.banner(id: UpdatesBannerId): UpdatesBanner? =
    banners.firstOrNull { it.id == id }
