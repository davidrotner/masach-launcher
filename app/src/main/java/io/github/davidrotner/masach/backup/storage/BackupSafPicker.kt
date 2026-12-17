package io.github.davidrotner.masach.backup.storage

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent

/**
 * Result parsing and launch helpers for SAF document pickers.
 *
 * The temporary grant returned with a `content://` result is used immediately
 * and never persisted. Callers must pass the returned URI directly to
 * [BackupStorage] and must not store it, call `takePersistableUriPermission`,
 * or resolve a `file://` path.
 */
object BackupSafPicker {
    fun parseResult(resultCode: Int, data: Intent?): BackupPickerOutcome =
        BackupPickerResults.parse(
            resultOk = resultCode == Activity.RESULT_OK,
            uri = data?.dataString,
        )

    /**
     * Starts a picker through [launcher] and maps a missing picker to
     * [BackupPickerLaunchResult.MissingPicker] instead of crashing.
     */
    fun launch(
        launcher: (Intent) -> Unit,
        intent: Intent,
    ): BackupPickerLaunchResult = launchPicker { launcher(intent) }

    fun startExportPicker(
        activity: Activity,
        requestCode: Int,
        suggestedName: String = BackupFileNaming.suggestedName(),
    ): BackupPickerLaunchResult = launch(
        launcher = { activity.startActivityForResult(it, requestCode) },
        intent = BackupSafIntents.createExportIntent(suggestedName),
    )

    fun startOpenPicker(
        activity: Activity,
        requestCode: Int,
    ): BackupPickerLaunchResult = launch(
        launcher = { activity.startActivityForResult(it, requestCode) },
        intent = BackupSafIntents.createOpenIntent(),
    )

    internal fun launchPicker(block: () -> Unit): BackupPickerLaunchResult {
        return try {
            block()
            BackupPickerLaunchResult.Launched
        } catch (_: ActivityNotFoundException) {
            BackupPickerLaunchResult.MissingPicker
        } catch (_: SecurityException) {
            BackupPickerLaunchResult.Unavailable
        }
    }
}

internal object BackupPickerResults {
    fun parse(resultOk: Boolean, uri: String?): BackupPickerOutcome {
        if (!resultOk) return BackupPickerOutcome.Cancelled
        if (!BackupContentUri.isValid(uri)) {
            return BackupPickerOutcome.Failed(BackupPickerFailure.INVALID_URI)
        }
        return BackupPickerOutcome.Selected(uri!!)
    }
}
