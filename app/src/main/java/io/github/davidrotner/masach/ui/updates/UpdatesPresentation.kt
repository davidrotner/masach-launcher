package io.github.davidrotner.masach.ui.updates

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

internal enum class UpdatesFocusArea {
    NOTES,
    ACTIONS,
    MODES,
}

internal enum class UpdatesActionId {
    CHECK_NOW,
    DOWNLOAD,
    INSTALL_NOW,
    CANCEL,
    RETRY,
    DELETE,
    DEFER,
    OPEN_INSTALL_PERMISSION,
    REQUEST_NOTIFICATION_PERMISSION,
}

internal enum class UpdatesBannerId {
    INSTALL_PERMISSION,
    INTERNET_PERMISSION,
    NETWORK_STATE_PERMISSION,
    NOTIFICATIONS_PERMISSION,
    DEFERRED,
    DOWNLOAD_COMPLETED,
    DOWNLOAD_FAILED,
    DOWNLOAD_CANCELLED,
    INSTALL_AWAITING,
    INSTALL_FAILED,
    INSTALL_CONFIRMED,
}

internal enum class UpdatesTone {
    Info,
    Warning,
    Error,
    Success,
}

internal data class UpdatesAction(
    val id: UpdatesActionId,
    val label: String,
    val description: String,
    val enabled: Boolean,
    val emphasized: Boolean = false,
    val disabledReason: String? = null,
)

internal data class UpdatesModeItem(
    val mode: UpdatesMode,
    val label: String,
    val description: String,
    val selected: Boolean,
    val focused: Boolean,
)

internal data class UpdatesBanner(
    val id: UpdatesBannerId,
    val text: String,
    val tone: UpdatesTone,
    val actionId: UpdatesActionId? = null,
    val actionLabel: String? = null,
)

internal data class UpdatesProgress(
    val fraction: Float,
    val percent: Int?,
    val text: String,
)

internal enum class UpdatesMessageKind {
    Info,
    Error,
}

internal data class UpdatesMessage(
    val kind: UpdatesMessageKind,
    val text: String,
) {
    companion object {
        fun info(text: String): UpdatesMessage = UpdatesMessage(UpdatesMessageKind.Info, text)
        fun error(text: String): UpdatesMessage = UpdatesMessage(UpdatesMessageKind.Error, text)
    }
}

internal sealed interface UpdatesAvailability {
    data object Initializing : UpdatesAvailability
    data object RuntimeUnavailable : UpdatesAvailability
    data object TrustUnavailable : UpdatesAvailability
    data class UnsupportedDevice(val deviceApi: Int) : UpdatesAvailability
    data object InstalledIdentityUnavailable : UpdatesAvailability
    data object NeverChecked : UpdatesAvailability
    data object NeedsCheck : UpdatesAvailability
    data class Checking(val operation: UpdatesOperationKind?) : UpdatesAvailability
    data class Current(
        val versionName: String,
        val versionCode: Long,
    ) : UpdatesAvailability

    data class UpdateAvailable(
        val update: UpdatesAvailableUpdate,
        val deferred: Boolean,
    ) : UpdatesAvailability
    data class Failed(val failure: UpdatesFailure) : UpdatesAvailability
}

internal enum class UpdatesDialogFocus {
    CONFIRM,
    CANCEL,
}

internal data class UpdatesInstallConfirmation(
    val versionName: String,
    val versionCode: Long,
    val title: String,
    val body: String,
    val versionLine: String,
    val confirmLabel: String,
    val cancelLabel: String,
    val focused: UpdatesDialogFocus,
)

internal data class UpdatesUi(
    val snapshot: UpdatesSnapshot,
    val availability: UpdatesAvailability,
    val installedVersionText: String,
    val lastSuccessfulCheckText: String,
    val statusTitle: String,
    val statusBody: String,
    val updateVersionText: String?,
    val updateSizeText: String?,
    val notesTitle: String?,
    val notesText: String?,
    val progress: UpdatesProgress?,
    val actions: List<UpdatesAction>,
    val modes: List<UpdatesModeItem>,
    val banners: List<UpdatesBanner>,
    val message: UpdatesMessage?,
    val focusArea: UpdatesFocusArea,
    val focusedActionId: UpdatesActionId?,
    val focusedMode: UpdatesMode,
    val modal: UpdatesInstallConfirmation?,
    val hintText: String,
)

internal const val UPDATES_TITLE = "עדכונים"
internal const val UPDATES_TRUST_UNAVAILABLE_TITLE = "עדכונים אינם זמינים"
internal const val UPDATES_CHECK_FAILED_TITLE = "הבדיקה לא הושלמה"
internal const val UPDATES_CURRENT_TITLE = "מעודכן"
internal const val UPDATES_INSTALL_CONFIRM_BODY =
    "פעולה זו מקומית לשלט בלבד. אישור מהטלפון או מהשרת אינו מתקבל. " +
        "לאחר האישור ייפתח מסך האישור של מערכת Android, וההתקנה תיחשב מוצלחת " +
        "רק אחרי דיווח קוד הגרסה החדש."

internal const val UPDATES_ACTION_CHECK_NOW = "בדוק עכשיו"
internal const val UPDATES_ACTION_INSTALL_NOW = "התקן עכשיו"
internal const val UPDATES_ACTION_DOWNLOAD = "הורד והתקן"

private val LAST_CHECK_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
private val LAST_CHECK_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.US)

/** Local wall-clock time; "today" when the check was today. */
internal fun formatLastSuccessfulCheck(
    epochSeconds: Long?,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    today: java.time.LocalDate = java.time.LocalDate.now(zone),
): String {
    if (epochSeconds == null) return "טרם בוצעה בדיקה"
    return try {
        val at = Instant.ofEpochSecond(epochSeconds).atZone(zone)
        if (at.toLocalDate() == today) "היום ב־${LAST_CHECK_TIME.format(at)}"
        else LAST_CHECK_DATE.format(at)
    } catch (_: DateTimeParseException) {
        "לא זמין"
    } catch (_: ArithmeticException) {
        "לא זמין"
    } catch (_: java.time.DateTimeException) {
        "לא זמין"
    }
}

/** One-line state for the settings list and preview. */
internal fun updatesBrief(snapshot: UpdatesSnapshot?): io.github.davidrotner.masach.ui.UpdatesBrief {
    val neutral = io.github.davidrotner.masach.ui.UpdatesTone.Neutral
    if (snapshot == null) return io.github.davidrotner.masach.ui.UpdatesBrief("לא זמין", "", neutral)
    val checked = formatLastSuccessfulCheck(snapshot.lastSuccessfulCheckAtEpochSeconds)
    return when (val a = mapAvailability(snapshot)) {
        is UpdatesAvailability.Current -> io.github.davidrotner.masach.ui.UpdatesBrief(
            UPDATES_CURRENT_TITLE, "גרסה ${a.versionName} · נבדק $checked · OK לבדיקה", io.github.davidrotner.masach.ui.UpdatesTone.Ok,
        )
        is UpdatesAvailability.UpdateAvailable -> io.github.davidrotner.masach.ui.UpdatesBrief(
            "יש גרסה חדשה", "${a.update.versionName} · OK לעדכון", io.github.davidrotner.masach.ui.UpdatesTone.New,
        )
        is UpdatesAvailability.Checking -> io.github.davidrotner.masach.ui.UpdatesBrief("בודק…", "", neutral)
        is UpdatesAvailability.Failed -> io.github.davidrotner.masach.ui.UpdatesBrief(UPDATES_CHECK_FAILED_TITLE, "OK לניסיון נוסף", neutral)
        UpdatesAvailability.TrustUnavailable,
        UpdatesAvailability.RuntimeUnavailable,
        UpdatesAvailability.InstalledIdentityUnavailable,
        is UpdatesAvailability.UnsupportedDevice,
        -> io.github.davidrotner.masach.ui.UpdatesBrief("לא זמינים", "", neutral)
        else -> io.github.davidrotner.masach.ui.UpdatesBrief("לא נבדק", "OK לבדיקה עכשיו", neutral)
    }
}

internal fun formatByteSize(bytes: Long): String {
    if (bytes < 0L) return "לא זמין"
    return when {
        bytes >= 1024L * 1024L -> String.format(
            Locale.US,
            "%.2f MB (%d בתים)",
            bytes.toDouble() / (1024.0 * 1024.0),
            bytes,
        )
        bytes >= 1024L -> String.format(
            Locale.US,
            "%.1f KB (%d בתים)",
            bytes.toDouble() / 1024.0,
            bytes,
        )
        else -> "$bytes בתים"
    }
}

internal fun formatInstalledVersion(name: String?, code: Long?): String {
    val safeName = name?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        safeName != null && code != null -> "$safeName (קוד $code)"
        safeName != null -> safeName
        code != null -> "קוד $code"
        else -> "לא זמין"
    }
}

internal fun formatUpdateVersion(update: UpdatesAvailableUpdate): String =
    "${update.versionName} (קוד ${update.versionCode})"

internal fun mapAvailability(snapshot: UpdatesSnapshot): UpdatesAvailability {
    if (!snapshot.initialized) return UpdatesAvailability.Initializing
    if (!snapshot.runtimeAvailable) return UpdatesAvailability.RuntimeUnavailable
    if (!snapshot.trustAnchorConfigured) return UpdatesAvailability.TrustUnavailable
    if (!snapshot.permissions.deviceSupported) {
        return UpdatesAvailability.UnsupportedDevice(snapshot.permissions.deviceApi)
    }
    if (!snapshot.installedIdentitySupported) {
        return UpdatesAvailability.InstalledIdentityUnavailable
    }
    if (snapshot.checkStatus == UpdatesCheckStatus.CHECKING ||
        snapshot.activeOperation?.kind == UpdatesOperationKind.CHECK
    ) {
        return UpdatesAvailability.Checking(snapshot.activeOperation?.kind)
    }
    val failure = snapshot.lastFailure
    if (snapshot.checkStatus == UpdatesCheckStatus.FAILED ||
        (snapshot.lastFailedOperation == UpdatesOperationKind.CHECK && failure != null)
    ) {
        return UpdatesAvailability.Failed(failure ?: UpdatesFailure.Unexpected)
    }
    if (snapshot.checkStatus == UpdatesCheckStatus.UP_TO_DATE) {
        val name = snapshot.installedVersionName?.trim().orEmpty().ifEmpty { "המותקנת" }
        val code = snapshot.installedVersionCode ?: 0L
        return UpdatesAvailability.Current(name, code)
    }
    if (snapshot.checkStatus == UpdatesCheckStatus.UPDATE_AVAILABLE) {
        val update = snapshot.availableUpdate
        if (update != null) {
            return UpdatesAvailability.UpdateAvailable(
                update = update,
                deferred = snapshot.deferredVersionName == update.versionName,
            )
        }
        return UpdatesAvailability.NeedsCheck
    }
    return when (snapshot.checkStatus) {
        UpdatesCheckStatus.NEVER_CHECKED -> UpdatesAvailability.NeverChecked
        UpdatesCheckStatus.NEEDS_CHECK -> UpdatesAvailability.NeedsCheck
        UpdatesCheckStatus.CHECKING -> UpdatesAvailability.Checking(null)
        UpdatesCheckStatus.UP_TO_DATE,
        UpdatesCheckStatus.UPDATE_AVAILABLE,
        UpdatesCheckStatus.FAILED,
        -> UpdatesAvailability.NeedsCheck
    }
}

internal fun updatesFailureDetail(failure: UpdatesFailure): String = when (failure) {
    is UpdatesFailure.Offline ->
        if (failure.timeout) "פסק הזמן של החיבור לרשת." else "אין חיבור לרשת."
    is UpdatesFailure.Server ->
        "לא הצלחנו לבדוק עדכונים כרגע."
    UpdatesFailure.ResponseRejected ->
        "תשובת ההפצה אינה תקינה או אינה מותרת."
    UpdatesFailure.NoStableRelease ->
        "לא נמצאה הפצת TV יציבה מאומתת."
    is UpdatesFailure.Verification -> when (failure.problem) {
        UpdatesVerificationProblem.MissingTrustAnchor ->
            "עוגן האמון אינו מוגדר במכשיר."
        UpdatesVerificationProblem.Expired ->
            "תוקף מסמך העדכון פג."
        UpdatesVerificationProblem.NotNewer ->
            "המהדורה אינה חדשה מהגרסה המותקנת."
        UpdatesVerificationProblem.KeyMismatch ->
            "מפתח החתימה אינו מוכר."
        UpdatesVerificationProblem.InvalidSignature ->
            "חתימת מסמך העדכון אינה תקינה."
        UpdatesVerificationProblem.InvalidMetadata ->
            "מסמך העדכון אינו עומד בחוזה."
        UpdatesVerificationProblem.VersionMismatch ->
            "שם או קוד הגרסה אינם תואמים."
        UpdatesVerificationProblem.ArtifactMismatch ->
            "הגרסה המותקנת שונה מזו שפורסמה."
        UpdatesVerificationProblem.UnsupportedContract ->
            "מסמך העדכון אינו תואם את החוזה הנתמך."
        UpdatesVerificationProblem.Other ->
            "מסמך העדכון נדחה באימות."
    }
    is UpdatesFailure.IncompatibleDevice -> failure.deviceApi?.let {
        "המכשיר אינו נתמך לעדכונים (API $it)."
    } ?: "המכשיר אינו נתמך לעדכונים."
    UpdatesFailure.InstalledIdentity ->
        "לא ניתן לאמת את זהות ההתקנה או החתימה המותקנת."
    is UpdatesFailure.InsufficientSpace ->
        "אין מספיק מקום פנוי (נדרש ${formatByteSize(failure.requiredBytes)}, " +
            "זמין ${formatByteSize(failure.availableBytes)})."
    UpdatesFailure.Integrity ->
        "קובץ העדכון פגום. הורידו אותו שוב."
    UpdatesFailure.Storage ->
        "לא ניתן לשמור את קובץ העדכון במכשיר."
    is UpdatesFailure.InstallRejected -> when (failure.problem) {
        UpdatesInstallProblem.PermissionRequired ->
            "נדרשה הרשאת התקנה ממקורות לא ידועים."
        UpdatesInstallProblem.NotForeground ->
            "אישור ההתקנה חייב להינתן במסך הפעיל ומהשלט בלבד."
        UpdatesInstallProblem.NotMainThread ->
            "לא ניתן לפתוח התקנה מחוץ לתהליך הראשי."
        UpdatesInstallProblem.NotProductionApp ->
            "ההתקנה מותרת רק לבניית הייצור של מסך."
        UpdatesInstallProblem.DeviceUnsupported ->
            "המכשיר אינו תומך בהתקנה זו."
        UpdatesInstallProblem.AlreadyInProgress ->
            "התקנה אחרת כבר ממתינה לאישור."
        UpdatesInstallProblem.Cancelled ->
            "ההתקנה בוטלה לפני השלמה."
        UpdatesInstallProblem.InvalidApk ->
            "קובץ ההתקנה אינו תקין או שאינו תואם את המטא־דאטה המאומתת."
        UpdatesInstallProblem.Conflict ->
            "קיימת התנגשות התקנה במכשיר."
        UpdatesInstallProblem.Storage ->
            "אין מקום או גישה לאחסון ההתקנה."
        UpdatesInstallProblem.Incompatible ->
            "הגרסה אינה תואמת את המכשיר."
        UpdatesInstallProblem.Timeout ->
            "פסק הזמן של תהליך ההתקנה."
        UpdatesInstallProblem.SessionFailed ->
            "לא ניתן להשלים את הפעלת ההתקנה במערכת."
        UpdatesInstallProblem.MissingUserAction ->
            "לא נמצא מסך אישור המערכת."
        UpdatesInstallProblem.SystemRejected ->
            "מערכת Android דחתה את ההתקנה."
        UpdatesInstallProblem.Unknown ->
            "ההתקנה נכשלה."
    }
    is UpdatesFailure.InstallNotConfirmed ->
        "קוד הגרסה החדש לא דווח אחרי ההתקנה (צפוי ${failure.expectedVersionCode}, " +
            "נצפה ${failure.observedVersionCode ?: "לא ידוע"})."
    UpdatesFailure.Cancelled ->
        "הפעולה בוטלה."
    UpdatesFailure.Unexpected ->
        "אירעה שגיאה לא צפויה."
}

internal fun updatesRejectionMessage(rejection: UpdatesRejection): String = when (rejection) {
    UpdatesRejection.NOT_INITIALIZED ->
        "מנוע העדכונים עדיין נטען. נסה שוב בעוד רגע."
    UpdatesRejection.NOT_AUTHORIZED ->
        "הפעולה אינה מורשית ממסך העדכונים המקומי."
    UpdatesRejection.AUTOMATIC_DISABLED ->
        "פעולה אוטומטית אינה מורשית במצב הנוכחי."
    UpdatesRejection.TRUST_UNAVAILABLE ->
        "עדכונים אינם זמינים: עוגן האמון אינו מוגדר במכשיר."
    UpdatesRejection.UNSUPPORTED_DEVICE ->
        "המכשיר אינו נתמך לעדכונים."
    UpdatesRejection.NO_VERIFIED_UPDATE ->
        "אין עדכון מאומת זמין."
    UpdatesRejection.METADATA_EXPIRED ->
        "תוקף מסמך העדכון פג. יש לבדוק שוב."
    UpdatesRejection.ALREADY_DOWNLOADED ->
        "ההורדה כבר הושלמה."
    UpdatesRejection.OPERATION_IN_PROGRESS ->
        "פעולה אחרת כבר רצה."
    UpdatesRejection.INSTALL_IN_PROGRESS ->
        "התקנה כבר ממתינה לאישור מערכת Android."
    UpdatesRejection.NOTHING_TO_CANCEL ->
        "אין פעולה פעילה לביטול."
    UpdatesRejection.CANNOT_CANCEL_INSTALL ->
        "לא ניתן לבטל התקנה שכבר נמסרה למערכת."
    UpdatesRejection.NO_DOWNLOADED_UPDATE ->
        "אין הורדה למחיקה."
    UpdatesRejection.DELETE_FAILED ->
        "לא ניתן למחוק את ההורדה."
    UpdatesRejection.ALREADY_DEFERRED ->
        "העדכון כבר נדחה."
    UpdatesRejection.NO_FAILED_OPERATION ->
        "אין פעולה כושלת לניסיון חוזר."
    UpdatesRejection.LOCAL_APPROVAL_REQUIRED ->
        "נדרש אישור מקומי מפורש בשלט."
    UpdatesRejection.NOT_FOREGROUND_LOCAL_APPROVAL ->
        "אישור ההתקנה חייב להינתן מהמסך הפעיל ומהשלט בלבד."
    UpdatesRejection.INSTALL_VALIDATION_REJECTED ->
        "אימות קובץ ההתקנה נכשל."
    UpdatesRejection.INSTALL_START_REJECTED ->
        "מערכת Android סירבה לפתוח את תהליך ההתקנה."
    UpdatesRejection.INSTALL_START_FAILED ->
        "לא ניתן לפתוח את תהליך ההתקנה של המערכת."
    UpdatesRejection.PERSISTENCE_FAILED ->
        "לא ניתן לשמור את מצב העדכונים."
    UpdatesRejection.OPERATION_NOT_STARTED ->
        "הפעולה לא החלה. נסה שוב."
    UpdatesRejection.SCHEDULING_FAILED ->
        "המצב נשמר במנוע העדכונים, אבל תזמון הבדיקה האוטומטית נכשל. נסה לבחור שוב."
    UpdatesRejection.RUNTIME_UNAVAILABLE ->
        "מנוע העדכונים אינו מחובר בגרסה זו."
    UpdatesRejection.UNKNOWN ->
        "הפעולה נדחתה."
}

private fun disabledForBase(snapshot: UpdatesSnapshot): String? {
    val p = snapshot.permissions
    return when {
        !snapshot.runtimeAvailable -> "מנוע העדכונים אינו מחובר בגרסה זו."
        !snapshot.initialized -> "מנוע העדכונים עדיין נטען."
        !p.deviceSupported -> "המכשיר אינו נתמך (API ${p.deviceApi})."
        !p.internetGranted -> "חסרה הרשאת INTERNET."
        else -> null
    }
}

private fun buildActions(
    snapshot: UpdatesSnapshot,
    availability: UpdatesAvailability,
): List<UpdatesAction> {
    if (!snapshot.runtimeAvailable) return emptyList()
    val actions = mutableListOf<UpdatesAction>()
    val p = snapshot.permissions
    val initialized = snapshot.initialized
    val deviceOk = p.deviceSupported
    val trustOk = snapshot.trustAnchorConfigured
    val awaiting = snapshot.installState is UpdatesInstallState.AwaitingSystemConfirmation
    val active = snapshot.activeOperation
    val baseDisabled = disabledForBase(snapshot)

    val checkReason = when {
        baseDisabled != null -> baseDisabled
        !snapshot.trustAnchorConfigured -> null
        awaiting -> "התקנה ממתינה לאישור מערכת Android."
        active != null -> "פעולה אחרת כבר רצה."
        else -> null
    }
    actions += UpdatesAction(
        id = UpdatesActionId.CHECK_NOW,
        label = UPDATES_ACTION_CHECK_NOW,
        description = "בדקו אם יש גרסה חדשה.",
        enabled = checkReason == null,
        emphasized = checkReason == null && snapshot.checkStatus != UpdatesCheckStatus.UPDATE_AVAILABLE,
        disabledReason = checkReason,
    )

    if (!trustOk) {
        // Trust missing: do not expose update download/install/defer/delete
        // actions for data that cannot be trusted; only permission guidance.
        if (!p.installPackagesGranted) {
            actions += UpdatesAction(
                id = UpdatesActionId.OPEN_INSTALL_PERMISSION,
                label = "פתח הרשאת התקנה",
                description = "פותח את הגדרות מערכת Android עבור התקנה ממקורות לא ידועים.",
                enabled = true,
            )
        }
        if (!p.notificationsGranted && snapshot.mode != UpdatesMode.MANUAL) {
            actions += UpdatesAction(
                id = UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION,
                label = "בקש הרשאת התראות",
                description = "מבקש הרשאת התראות כדי להציג עדכון זמין בבית.",
                enabled = true,
            )
        }
        return actions
    }

    if (availability is UpdatesAvailability.UpdateAvailable) {
        when (snapshot.downloadState) {
            UpdatesDownloadState.None -> {
                val reason = baseDisabled ?: when {
                    awaiting -> "התקנה ממתינה לאישור מערכת Android."
                    active != null -> "פעולה אחרת כבר רצה."
                    snapshot.availableUpdate == null -> "אין עדכון מאומת זמין."
                    else -> null
                }
                actions += UpdatesAction(
                    id = UpdatesActionId.DOWNLOAD,
                    label = UPDATES_ACTION_DOWNLOAD,
                    description = "ההתקנה תתחיל רק לאחר אישור בשלט.",
                    enabled = reason == null,
                    emphasized = reason == null,
                    disabledReason = reason,
                )
            }
            is UpdatesDownloadState.Failed,
            is UpdatesDownloadState.Cancelled,
            -> {
                if (snapshot.lastFailedOperation == UpdatesOperationKind.DOWNLOAD) {
                    val reason = baseDisabled ?: when {
                        awaiting -> "התקנה ממתינה לאישור מערכת Android."
                        active != null -> "פעולה אחרת כבר רצה."
                        snapshot.availableUpdate == null -> "אין עדכון מאומת זמין."
                        else -> null
                    }
                    actions += UpdatesAction(
                        id = UpdatesActionId.RETRY,
                        label = "נסה שוב להורדה",
                        description = "מנסה שוב להוריד את העדכון המאומת.",
                        enabled = reason == null,
                        emphasized = reason == null,
                        disabledReason = reason,
                    )
                } else {
                    val reason = baseDisabled ?: when {
                        awaiting -> "התקנה ממתינה לאישור מערכת Android."
                        active != null -> "פעולה אחרת כבר רצה."
                        else -> null
                    }
                    actions += UpdatesAction(
                        id = UpdatesActionId.DOWNLOAD,
                        label = UPDATES_ACTION_DOWNLOAD,
                        description = "הורדת הגרסה החדשה.",
                        enabled = reason == null,
                        emphasized = reason == null,
                        disabledReason = reason,
                    )
                }
            }
            is UpdatesDownloadState.Completed -> {
                val reason = when {
                    !initialized -> "מנוע העדכונים עדיין נטען."
                    !trustOk -> "עדכונים אינם זמינים ללא עוגן אמון."
                    !deviceOk -> "המכשיר אינו נתמך."
                    awaiting -> "התקנה כבר ממתינה לאישור מערכת Android."
                    active != null -> "פעולה אחרת כבר רצה."
                    !p.installPackagesGranted -> "נדרשת הרשאת התקנה ממקורות לא ידועים."
                    snapshot.availableUpdate == null -> "אין עדכון מאומת זמין."
                    else -> null
                }
                actions += UpdatesAction(
                    id = UpdatesActionId.INSTALL_NOW,
                    label = if (awaiting) "ממתין לאישור מערכת…" else UPDATES_ACTION_INSTALL_NOW,
                    description = "פתיחת אישור התקנה מקומית בשלט, ואז בקשת התקנה ממערכת Android.",
                    enabled = reason == null,
                    emphasized = reason == null,
                    disabledReason = reason,
                )
            }
            is UpdatesDownloadState.InProgress -> Unit
        }
    } else if (snapshot.downloadState is UpdatesDownloadState.Completed) {
        val reason = when {
            !initialized -> "מנוע העדכונים עדיין נטען."
            !trustOk -> "עדכונים אינם זמינים ללא עוגן אמון."
            !deviceOk -> "המכשיר אינו נתמך."
            awaiting -> "התקנה כבר ממתינה לאישור מערכת Android."
            active != null -> "פעולה אחרת כבר רצה."
            !p.installPackagesGranted -> "נדרשת הרשאת התקנה ממקורות לא ידועים."
            snapshot.availableUpdate == null -> "אין עדכון מאומת זמין."
            else -> null
        }
        actions += UpdatesAction(
            id = UpdatesActionId.INSTALL_NOW,
            label = if (awaiting) "ממתין לאישור מערכת…" else UPDATES_ACTION_INSTALL_NOW,
            description = "פתיחת אישור התקנה מקומית בשלט, ואז בקשת התקנה ממערכת Android.",
            enabled = reason == null,
            emphasized = reason == null,
            disabledReason = reason,
        )
    }

    if (active != null &&
        (active.kind == UpdatesOperationKind.CHECK ||
            active.kind == UpdatesOperationKind.DOWNLOAD)
    ) {
        val reason = if (!initialized) "מנוע העדכונים עדיין נטען." else null
        actions += UpdatesAction(
            id = UpdatesActionId.CANCEL,
            label = if (active.kind == UpdatesOperationKind.CHECK) {
                "ביטול הבדיקה"
            } else {
                "ביטול ההורדה"
            },
            description = "מבטל את הפעולה הפעילה ברקע.",
            enabled = reason == null,
            disabledReason = reason,
        )
    }

    if (snapshot.lastFailedOperation == UpdatesOperationKind.CHECK &&
        snapshot.lastFailure != null
    ) {
        val reason = when {
            baseDisabled != null -> baseDisabled
            awaiting -> "התקנה ממתינה לאישור מערכת Android."
            active != null -> "פעולה אחרת כבר רצה."
            else -> null
        }
        actions += UpdatesAction(
            id = UpdatesActionId.RETRY,
            label = "נסה שוב",
            description = "מנסה שוב את הבדיקה שנכשלה.",
            enabled = reason == null,
            emphasized = reason == null,
            disabledReason = reason,
        )
    }

    val downloadForDelete = snapshot.downloadState
    val canDelete = downloadForDelete is UpdatesDownloadState.Completed ||
        downloadForDelete is UpdatesDownloadState.Failed ||
        downloadForDelete is UpdatesDownloadState.Cancelled
    if (canDelete) {
        val reason = when {
            !initialized -> "מנוע העדכונים עדיין נטען."
            !trustOk -> "עדכונים אינם זמינים ללא עוגן אמון."
            awaiting -> "התקנה ממתינה לאישור מערכת Android."
            active != null -> "פעולה אחרת כבר רצה."
            else -> null
        }
        actions += UpdatesAction(
            id = UpdatesActionId.DELETE,
            label = "מחק הורדה",
            description = "מוחק את קובץ ההורדה הפרטי של מסך מהמכשיר.",
            enabled = reason == null,
            disabledReason = reason,
        )
    }

    if (availability is UpdatesAvailability.UpdateAvailable && !availability.deferred) {
        val reason = when {
            !initialized -> "מנוע העדכונים עדיין נטען."
            !trustOk -> "עדכונים אינם זמינים ללא עוגן אמון."
            awaiting -> "התקנה ממתינה לאישור מערכת Android."
            active != null -> "פעולה אחרת כבר רצה."
            snapshot.availableUpdate == null -> "אין עדכון מאומת זמין."
            else -> null
        }
        actions += UpdatesAction(
            id = UpdatesActionId.DEFER,
            label = "דחה לעדכון הבא",
            description = "מסתיר את הצעת העדכון הנוכחית; הפעולה אינה מוחקת הורדה קיימת.",
            enabled = reason == null,
            disabledReason = reason,
        )
    }

    if (!p.installPackagesGranted) {
        actions += UpdatesAction(
            id = UpdatesActionId.OPEN_INSTALL_PERMISSION,
            label = "פתח הרשאת התקנה",
            description = "פותח את הגדרות מערכת Android עבור התקנה ממקורות לא ידועים.",
            enabled = true,
        )
    }

    if (!p.notificationsGranted && snapshot.mode != UpdatesMode.MANUAL) {
        actions += UpdatesAction(
            id = UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION,
            label = "בקש הרשאת התראות",
            description = "מבקש הרשאת התראות כדי להציג עדכון זמין בבית.",
            enabled = true,
        )
    }
    return actions
}

private fun buildBanners(snapshot: UpdatesSnapshot): List<UpdatesBanner> {
    if (!snapshot.runtimeAvailable) return emptyList()
    val banners = mutableListOf<UpdatesBanner>()
    val p = snapshot.permissions

    if (!p.installPackagesGranted) {
        banners += UpdatesBanner(
            id = UpdatesBannerId.INSTALL_PERMISSION,
            text = "נדרשת הרשאת התקנה ממקורות לא ידועים עבור מסך. " +
                "פתח את מסך ההרשאות בשלט ואשר, ואז חזור לכאן.",
            tone = UpdatesTone.Warning,
            actionId = UpdatesActionId.OPEN_INSTALL_PERMISSION,
            actionLabel = "פתח הרשאות",
        )
    }
    if (!p.internetGranted) {
        banners += UpdatesBanner(
            id = UpdatesBannerId.INTERNET_PERMISSION,
            text = "חסרה הרשאת INTERNET בבנייה. לא ניתן לבדוק או להוריד עדכונים.",
            tone = UpdatesTone.Error,
        )
    }
    if (!p.networkStateGranted) {
        banners += UpdatesBanner(
            id = UpdatesBannerId.NETWORK_STATE_PERMISSION,
            text = "חסרה הרשאת ACCESS_NETWORK_STATE; בדיקה אוטומטית תמשיך " +
                "אך הורדה אוטומטית לא תופעל.",
            tone = UpdatesTone.Warning,
        )
    }
    if (!p.notificationsGranted && snapshot.mode != UpdatesMode.MANUAL) {
        banners += UpdatesBanner(
            id = UpdatesBannerId.NOTIFICATIONS_PERMISSION,
            text = "התראות אינן זמינות. הבדיקה היומית תמשיך, אבל עדכון זמין " +
                "לא יוצג בהתראה בבית.",
            tone = UpdatesTone.Warning,
            actionId = UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION,
            actionLabel = "בקש הרשאת התראות",
        )
    }
    if (snapshot.trustAnchorConfigured) {
        when (val download = snapshot.downloadState) {
            is UpdatesDownloadState.Completed -> {
                banners += UpdatesBanner(
                    id = UpdatesBannerId.DOWNLOAD_COMPLETED,
                    text = "ההורדה הושלמה ואומתה (${formatByteSize(download.sizeBytes)}). " +
                        "אפשר לבחור ״$UPDATES_ACTION_INSTALL_NOW״.",
                    tone = UpdatesTone.Success,
                )
            }
            is UpdatesDownloadState.Failed -> {
                banners += UpdatesBanner(
                    id = UpdatesBannerId.DOWNLOAD_FAILED,
                    text = "ההורדה נכשלה: ${updatesFailureDetail(download.failure)}",
                    tone = UpdatesTone.Error,
                )
            }
            is UpdatesDownloadState.Cancelled -> {
                banners += UpdatesBanner(
                    id = UpdatesBannerId.DOWNLOAD_CANCELLED,
                    text = "ההורדה בוטלה. אפשר לנסות שוב.",
                    tone = UpdatesTone.Info,
                )
            }
            else -> Unit
        }
        when (val install = snapshot.installState) {
            is UpdatesInstallState.AwaitingSystemConfirmation -> {
                banners += UpdatesBanner(
                    id = UpdatesBannerId.INSTALL_AWAITING,
                    text = if (install.userActionPending) {
                        "נדרשת פעולה במסך מערכת Android להשלמת ההתקנה של " +
                            "${install.versionName}. האישור ניתן בשלט בלבד."
                    } else {
                        "התקנת ${install.versionName} ממתינה לאישור מערכת Android. " +
                            "האישור ניתן בשלט בלבד."
                    },
                    tone = UpdatesTone.Info,
                )
            }
            is UpdatesInstallState.Failed -> {
                banners += UpdatesBanner(
                    id = UpdatesBannerId.INSTALL_FAILED,
                    text = "ההתקנה נכשלה: ${updatesFailureDetail(install.failure)}",
                    tone = UpdatesTone.Error,
                )
            }
            is UpdatesInstallState.Confirmed -> {
                banners += UpdatesBanner(
                    id = UpdatesBannerId.INSTALL_CONFIRMED,
                    text = "העדכון הותקן ואומת: ${install.versionName} " +
                        "(קוד ${install.versionCode}).",
                    tone = UpdatesTone.Success,
                )
            }
            UpdatesInstallState.Idle -> Unit
        }
    }
    val availability = mapAvailability(snapshot)
    if (availability is UpdatesAvailability.UpdateAvailable && availability.deferred) {
        banners += UpdatesBanner(
            id = UpdatesBannerId.DEFERRED,
            text = "העדכון ${availability.update.versionName} נדחה. " +
                "אפשר להוריד או לבדוק שוב בכל עת.",
            tone = UpdatesTone.Info,
        )
    }
    return banners
}

private fun modeItems(
    snapshot: UpdatesSnapshot,
    focusArea: UpdatesFocusArea,
    focusedMode: UpdatesMode,
): List<UpdatesModeItem> {
    fun item(
        mode: UpdatesMode,
        label: String,
        description: String,
    ) = UpdatesModeItem(
        mode = mode,
        label = label,
        description = description,
        selected = snapshot.mode == mode,
        focused = focusArea == UpdatesFocusArea.MODES && focusedMode == mode,
    )

    return listOf(
        item(
            mode = UpdatesMode.MANUAL,
            label = "כבויה",
            description = "בדיקה רק בלחיצה על ״$UPDATES_ACTION_CHECK_NOW״; ללא תזמון וללא הודעה.",
        ),
        item(
            mode = UpdatesMode.CHECK_NOTIFY,
            label = "בדיקה יומית",
            description = "בדיקה יומית ברשת; התראה בבית בלעדית כשיש עדכון. ללא הורדה אוטומטית.",
        ),
        item(
            mode = UpdatesMode.AUTO_DOWNLOAD,
            label = "בדיקה והורדה",
            description = "בדיקה יומית; הורדה אוטומטית רק ברשת לא מחויבת ובמקום פנוי. " +
                "התקנה תמיד באישור מקומי בשלט.",
        ),
    )
}

internal fun buildUpdatesUi(
    snapshot: UpdatesSnapshot,
    local: UpdatesLocalState,
): UpdatesUi {
    val availability = mapAvailability(snapshot)
    val p = snapshot.permissions
    val actions = buildActions(snapshot, availability)
    val resolvedMode = local.focusedMode ?: snapshot.mode
    val resolvedActionId = local.focusedActionId.takeIf { id ->
        actions.any { it.id == id }
    } ?: actions.firstOrNull()?.id
    val modal = if (local.installConfirmVisible && canOpenInstallConfirmation(snapshot)) {
        val update = snapshot.availableUpdate
        UpdatesInstallConfirmation(
            versionName = update?.versionName ?: "העדכון",
            versionCode = update?.versionCode ?: 0L,
            title = "אישור התקנה מקומית",
            body = UPDATES_INSTALL_CONFIRM_BODY,
            versionLine = "גרסה ${update?.versionName ?: "לא ידועה"} " +
                "(קוד ${update?.versionCode ?: 0L})",
            confirmLabel = "אשר התקנה",
            cancelLabel = "ביטול",
            focused = local.installConfirmFocus,
        )
    } else {
        null
    }

    val installedText = formatInstalledVersion(
        snapshot.installedVersionName,
        snapshot.installedVersionCode,
    )
    val lastCheckText = formatLastSuccessfulCheck(snapshot.lastSuccessfulCheckAtEpochSeconds)

    val statusTitle: String
    val statusBody: String
    when (availability) {
        UpdatesAvailability.Initializing -> {
            statusTitle = "טוען עדכונים…"
            statusBody = "מאתחל את מנוע העדכונים המקומי."
        }
        UpdatesAvailability.RuntimeUnavailable -> {
            statusTitle = UPDATES_TRUST_UNAVAILABLE_TITLE
            statusBody = "מנוע העדכונים אינו מחובר בגרסה זו. לא ניתן לבדוק, " +
                "להוריד או להתקין עדכונים."
        }
        UpdatesAvailability.TrustUnavailable -> {
            statusTitle = UPDATES_TRUST_UNAVAILABLE_TITLE
            statusBody = "אי אפשר לאמת עדכונים במכשיר הזה."
        }
        is UpdatesAvailability.UnsupportedDevice -> {
            statusTitle = "עדכונים אינם זמינים במכשיר זה"
            statusBody = "נדרשת מערכת Android API " +
                "${UpdatesPermissions.MIN_DEVICE_API}–${UpdatesPermissions.MAX_DEVICE_API} " +
                "(זוהה API ${availability.deviceApi})."
        }
        UpdatesAvailability.InstalledIdentityUnavailable -> {
            statusTitle = "לא ניתן לאמת את ההתקנה הנוכחית"
            statusBody = "לא ניתן לעדכן את הגרסה המותקנת."
        }
        UpdatesAvailability.NeverChecked -> {
            statusTitle = "טרם נבדק"
            statusBody = "בחרו ״$UPDATES_ACTION_CHECK_NOW״."
        }
        UpdatesAvailability.NeedsCheck -> {
            statusTitle = "הגיע הזמן לבדוק עדכונים"
            statusBody = "בחרו ״$UPDATES_ACTION_CHECK_NOW״."
        }
        is UpdatesAvailability.Checking -> {
            statusTitle = "בודק עדכונים…"
            statusBody = "הבדיקה תסתיים בעוד רגע."
        }
        is UpdatesAvailability.Current -> {
            statusTitle = UPDATES_CURRENT_TITLE
            statusBody = "הגרסה האחרונה כבר מותקנת."
        }
        is UpdatesAvailability.UpdateAvailable -> {
            statusTitle = "יש עדכון חדש"
            statusBody = if (availability.deferred) {
                "גרסה ${formatUpdateVersion(availability.update)} אומתה בחתימה; " +
                    "ההצעה נדחתה אך אפשר עדיין לבחור להוריד."
            } else {
                "גרסה ${formatUpdateVersion(availability.update)} אומתה בחתימה " +
                    "ומוכנה להורדה."
            }
        }
        is UpdatesAvailability.Failed -> {
            statusTitle = UPDATES_CHECK_FAILED_TITLE
            statusBody = "${updatesFailureDetail(availability.failure)} אפשר לנסות שוב."
        }
    }

    val availableForDetails = (availability as? UpdatesAvailability.UpdateAvailable)?.update
        ?.takeIf { snapshot.trustAnchorConfigured }
    val updateVersionText = availableForDetails?.let {
        "גרסה זמינה: ${formatUpdateVersion(it)}"
    }
    val updateSizeText = availableForDetails?.let {
        "גודל: ${formatByteSize(it.sizeBytes)}"
    }
    val notesText = availableForDetails?.let { update ->
        update.releaseNotes?.takeIf { it.isNotBlank() } ?: "לא צורפו הערות מהדורה."
    }

    val progress = if (snapshot.trustAnchorConfigured) {
        (snapshot.downloadState as? UpdatesDownloadState.InProgress)?.let { download ->
            val total = download.totalBytes
            val bytes = download.bytesDownloaded.coerceAtLeast(0L)
            val fraction = if (total > 0L) {
                (bytes.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat()
            } else {
                0f
            }
            val percent = if (total > 0L) {
                ((bytes.toDouble() / total.toDouble()) * 100.0)
                    .coerceIn(0.0, 100.0)
                    .toInt()
            } else {
                null
            }
            UpdatesProgress(
                fraction = fraction,
                percent = percent,
                text = if (total > 0L) {
                    "מוריד ${formatByteSize(bytes)} מתוך ${formatByteSize(total)} · $percent%"
                } else {
                    "מוריד ${formatByteSize(bytes)}"
                },
            )
        }
    } else {
        null
    }

    val hint = when {
        modal != null -> "← → בחירה · OK אישור · BACK ביטול"
        local.focusArea == UpdatesFocusArea.NOTES &&
            notesText != null -> "↑ ↓ גלילה · ← → חזרה · BACK סגירה"
        else -> "BACK חזרה · ← → בחירה · ↑ ↓ מעבר בין פעולות למצבים · OK הפעלה"
    }

    return UpdatesUi(
        snapshot = snapshot,
        availability = availability,
        installedVersionText = installedText,
        lastSuccessfulCheckText = lastCheckText,
        statusTitle = statusTitle,
        statusBody = statusBody,
        updateVersionText = updateVersionText,
        updateSizeText = updateSizeText,
        notesTitle = if (availableForDetails != null) "שינויים" else null,
        notesText = notesText,
        progress = progress,
        actions = actions,
        modes = modeItems(snapshot, local.focusArea, resolvedMode),
        banners = buildBanners(snapshot),
        message = local.message,
        focusArea = local.focusArea,
        focusedActionId = resolvedActionId,
        focusedMode = resolvedMode,
        modal = modal,
        hintText = hint,
    )
}

internal fun canOpenInstallConfirmation(snapshot: UpdatesSnapshot): Boolean =
    snapshot.exactInstallTarget() != null

/**
 * Exact current verified APK target eligible for explicit local confirmation.
 * Any missing runtime/trust/hash, incomplete/mismatched download, pending
 * install or active operation fails closed.
 */
internal fun UpdatesSnapshot.exactInstallTarget(): UpdatesInstallTarget? {
    val p = permissions
    if (!runtimeAvailable || !initialized || !trustAnchorConfigured || !installedIdentitySupported) {
        return null
    }
    if (!p.deviceSupported || !p.installPackagesGranted) return null
    val update = availableUpdate ?: return null
    if (update.sha256.isBlank() || update.versionName.isBlank() || update.versionCode <= 0L ||
        update.sizeBytes <= 0L
    ) {
        return null
    }
    val completed = downloadState as? UpdatesDownloadState.Completed ?: return null
    if (completed.versionName != update.versionName ||
        completed.sizeBytes != update.sizeBytes ||
        (completed.versionCode != null && completed.versionCode != update.versionCode) ||
        (completed.sha256 != null && completed.sha256 != update.sha256)
    ) {
        return null
    }
    if (installState is UpdatesInstallState.AwaitingSystemConfirmation) return null
    if (activeOperation != null) return null
    return UpdatesInstallTarget(
        versionName = update.versionName,
        versionCode = update.versionCode,
        sizeBytes = update.sizeBytes,
        minApi = update.minApi,
        expiresAt = update.expiresAt,
        sha256 = update.sha256,
    )
}

internal fun UpdatesUi.allDisplayText(): String = buildList {
    add(UPDATES_TITLE)
    add(installedVersionText)
    add(lastSuccessfulCheckText)
    add(statusTitle)
    add(statusBody)
    updateVersionText?.let(::add)
    updateSizeText?.let(::add)
    notesTitle?.let(::add)
    notesText?.let(::add)
    progress?.let { add(it.text) }
    banners.forEach { add(it.text); it.actionLabel?.let(::add) }
    message?.let { add(it.text) }
    actions.forEach { add(it.label); add(it.description); it.disabledReason?.let(::add) }
    modes.forEach { add(it.label); add(it.description) }
    modal?.let {
        add(it.title)
        add(it.body)
        add(it.versionLine)
        add(it.confirmLabel)
        add(it.cancelLabel)
    }
}.joinToString("\n")
