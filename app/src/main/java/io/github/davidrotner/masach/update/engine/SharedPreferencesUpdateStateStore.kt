package io.github.davidrotner.masach.update.engine

import android.content.Context
import java.util.Base64

/**
 * Private SharedPreferences persistence for the update engine.
 *
 * Only the mode, last successful check time, unsigned display notes, deferred
 * version name, pending install request and the ORIGINAL signed metadata and
 * signature bytes (Base64) are stored. [io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata]
 * is never serialized; startup always re-verifies the raw bytes. No local file
 * paths, URLs, tokens or credentials are stored.
 */
class SharedPreferencesUpdateStateStore(context: Context) : UpdateStateStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    override fun read(): UpdatePersistedState {
        val mode = when (val raw = prefs.getString(KEY_MODE, null)) {
            UpdateMode.MANUAL.name -> UpdateMode.MANUAL
            UpdateMode.CHECK_AND_NOTIFY.name -> UpdateMode.CHECK_AND_NOTIFY
            UpdateMode.AUTO_DOWNLOAD.name -> UpdateMode.AUTO_DOWNLOAD
            else -> UpdateMode.MANUAL
        }
        val lastSuccess = prefs.getLong(KEY_LAST_SUCCESS, -1L).takeIf { it > 0L }
        val metadata = decodeBytes(prefs.getString(KEY_METADATA_BYTES, null))
        val signature = decodeBytes(prefs.getString(KEY_SIGNATURE_BYTES, null))
        val releaseNotes = prefs.getString(KEY_RELEASE_NOTES, null)
        val deferred = prefs.getString(KEY_DEFERRED_VERSION, null)
        val pending = readPendingInstall()
        return UpdatePersistedState(
            mode = mode,
            lastSuccessfulCheckAtEpochSeconds = lastSuccess,
            metadataBytes = metadata,
            signatureBytes = signature,
            releaseNotes = if (metadata != null && signature != null) releaseNotes else null,
            deferredVersionName = deferred,
            pendingInstall = pending,
        )
    }

    @Synchronized
    override fun write(state: UpdatePersistedState): Boolean {
        val editor = prefs.edit().clear()
        editor.putString(KEY_MODE, state.mode.name)
        state.lastSuccessfulCheckAtEpochSeconds?.let {
            editor.putLong(KEY_LAST_SUCCESS, it)
        }
        if (state.metadataBytes != null && state.signatureBytes != null) {
            editor.putString(KEY_METADATA_BYTES, encodeBytes(state.metadataBytes))
            editor.putString(KEY_SIGNATURE_BYTES, encodeBytes(state.signatureBytes))
            state.releaseNotes?.let { editor.putString(KEY_RELEASE_NOTES, it) }
        }
        state.deferredVersionName?.let { editor.putString(KEY_DEFERRED_VERSION, it) }
        state.pendingInstall?.let { pending ->
            editor.putString(KEY_PENDING_REQUEST, pending.requestId)
            editor.putLong(KEY_PENDING_EXPECTED_CODE, pending.expectedVersionCode.toLong())
            editor.putString(KEY_PENDING_EXPECTED_NAME, pending.expectedVersionName)
            editor.putLong(KEY_PENDING_PREVIOUS_CODE, pending.previousVersionCode)
        }
        return try {
            editor.commit()
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun readPendingInstall(): PendingInstallRecord? {
        val requestId = prefs.getString(KEY_PENDING_REQUEST, null) ?: return null
        val expectedCode = prefs.getLong(KEY_PENDING_EXPECTED_CODE, -1L)
        val expectedName = prefs.getString(KEY_PENDING_EXPECTED_NAME, null) ?: return null
        val previousCode = prefs.getLong(KEY_PENDING_PREVIOUS_CODE, -1L)
        if (requestId.isBlank() || expectedCode <= 0L ||
            expectedCode > Int.MAX_VALUE.toLong() || expectedName.isBlank() ||
            previousCode <= 0L
        ) {
            return null
        }
        return try {
            PendingInstallRecord(
                requestId = requestId,
                expectedVersionCode = expectedCode.toInt(),
                expectedVersionName = expectedName,
                previousVersionCode = previousCode,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun encodeBytes(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun decodeBytes(value: String?): ByteArray? {
        if (value.isNullOrEmpty()) return null
        return try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val PREFERENCES_NAME = "masach_update_engine"

        private const val KEY_MODE = "mode"
        private const val KEY_LAST_SUCCESS = "last_success_epoch_seconds"
        private const val KEY_METADATA_BYTES = "signed_metadata_bytes_b64"
        private const val KEY_SIGNATURE_BYTES = "signed_metadata_sig_bytes_b64"
        private const val KEY_RELEASE_NOTES = "release_notes_display"
        private const val KEY_DEFERRED_VERSION = "deferred_version_name"
        private const val KEY_PENDING_REQUEST = "pending_install_request_id"
        private const val KEY_PENDING_EXPECTED_CODE = "pending_install_expected_code"
        private const val KEY_PENDING_EXPECTED_NAME = "pending_install_expected_name"
        private const val KEY_PENDING_PREVIOUS_CODE = "pending_install_previous_code"
    }
}
