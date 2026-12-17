package io.github.davidrotner.masach.update.install

import android.content.Context
import android.content.SharedPreferences

internal interface InstallStateEditor {
    fun putString(key: String, value: String)
    fun putLong(key: String, value: Long)
    fun remove(key: String)
}

internal interface InstallStateBackend {
    fun getString(key: String): String?
    fun getLong(key: String, default: Long): Long
    fun edit(block: (InstallStateEditor) -> Unit): Boolean
}

private class SharedPreferencesInstallStateBackend(
    context: Context,
) : InstallStateBackend {
    private val prefs = context.applicationContext.getSharedPreferences(
        "masach_update_install",
        Context.MODE_PRIVATE,
    )

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)

    override fun edit(block: (InstallStateEditor) -> Unit): Boolean {
        val editor = prefs.edit()
        block(object : InstallStateEditor {
            override fun putString(key: String, value: String) {
                editor.putString(key, value)
            }

            override fun putLong(key: String, value: Long) {
                editor.putLong(key, value)
            }

            override fun remove(key: String) {
                editor.remove(key)
            }
        })
        return editor.commit()
    }
}

internal data class PendingInstallRequest(
    val requestId: String,
    val expectedVersionCode: Long?,
    val expectedVersionName: String?,
    val previousVersionCode: Long?,
    val startedAtMs: Long,
    val expiresAtMs: Long,
) {
    val isCommitPrepared: Boolean
        get() = expectedVersionCode != null && expectedVersionCode > 0L &&
            !expectedVersionName.isNullOrEmpty() &&
            previousVersionCode != null && previousVersionCode > 0L &&
            startedAtMs > 0L && expiresAtMs > startedAtMs
}

/**
 * Small private state store for active install requests and the last outcome.
 * Only version codes/names, request ids, timestamps and enum names are stored;
 * no paths or metadata bytes.
 *
 * All state transitions clear only the matching request id. A terminal outcome
 * for a request is recorded at most once and never overwrites a newer active
 * request or a newer terminal request.
 */
internal class UpdateInstallStore internal constructor(
    private val backend: InstallStateBackend,
) {
    constructor(context: Context) : this(SharedPreferencesInstallStateBackend(context))

    fun beginPending(
        requestId: String,
        startedAtMs: Long,
        expiresAtMs: Long,
    ): Boolean {
        require(requestId.isNotEmpty()) { "requestId required" }
        require(startedAtMs > 0L && expiresAtMs > startedAtMs) { "Invalid pending expiry" }
        return synchronized(LOCK) {
            val existing = readPendingInternal()
            if (existing != null && existing.expiresAtMs > startedAtMs) {
                return false
            }
            backend.edit { editor ->
                editor.putString(KEY_PENDING_REQUEST, requestId)
                editor.remove(KEY_EXPECTED_VERSION_CODE)
                editor.remove(KEY_EXPECTED_VERSION_NAME)
                editor.remove(KEY_PREVIOUS_VERSION_CODE)
                editor.putLong(KEY_STARTED_AT_MS, startedAtMs)
                editor.putLong(KEY_EXPIRES_AT_MS, expiresAtMs)
                editor.remove(KEY_COMMIT_PREPARED_AT_MS)
            }
        }
    }

    /** Any unexpired pending request, before or after pre-commit preparation. */
    fun activePending(nowMs: Long): PendingInstallRequest? = synchronized(LOCK) {
        readPendingInternal()?.takeIf { it.expiresAtMs > nowMs }
    }

    /** Pending request that has been prepared for system installer callbacks. */
    fun statusPending(nowMs: Long): PendingInstallRequest? = synchronized(LOCK) {
        readPendingInternal()
            ?.takeIf { it.expiresAtMs > nowMs && it.isCommitPrepared }
    }

    /**
     * Clears an expired or malformed pending request and returns its id so
     * callers can invalidate in-memory approvals. Never clears a live request.
     */
    fun recoverExpired(nowMs: Long): String? = synchronized(LOCK) {
        val rawId = backend.getString(KEY_PENDING_REQUEST) ?: return null
        val pending = readPendingInternal()
        if (pending != null && pending.expiresAtMs > nowMs) return null
        clearPendingInternal()
        rawId
    }

    fun updatePendingForCommit(
        requestId: String,
        expectedVersionCode: Long,
        expectedVersionName: String,
        previousVersionCode: Long,
        nowMs: Long,
    ): Boolean = synchronized(LOCK) {
        if (expectedVersionCode <= 0L || expectedVersionName.isEmpty() ||
            previousVersionCode <= 0L
        ) {
            return false
        }
        val pending = readPendingInternal() ?: return false
        if (pending.requestId != requestId || pending.expiresAtMs <= nowMs) return false
        backend.edit { editor ->
            editor.putLong(KEY_EXPECTED_VERSION_CODE, expectedVersionCode)
            editor.putString(KEY_EXPECTED_VERSION_NAME, expectedVersionName)
            editor.putLong(KEY_PREVIOUS_VERSION_CODE, previousVersionCode)
            editor.putLong(KEY_COMMIT_PREPARED_AT_MS, nowMs)
        }
    }

    fun clearPendingIfMatches(requestId: String): Boolean = synchronized(LOCK) {
        val pending = readPendingInternal()
        if (pending?.requestId != requestId) {
            val rawId = backend.getString(KEY_PENDING_REQUEST)
            if (rawId != requestId) return false
        }
        clearPendingInternal()
        true
    }

    fun saveNonTerminalOutcomeIfCurrent(
        requestId: String,
        outcome: UpdateInstallOutcome,
        nowMs: Long,
    ): Boolean = synchronized(LOCK) {
        val pending = readPendingInternal()
        if (pending?.requestId != requestId || pending.expiresAtMs <= nowMs) return false
        if (readLastOutcomeInternal() == outcome) return false
        saveLastOutcomeInternal(outcome)
        true
    }

    /**
     * Records one terminal outcome for [requestId], clears only matching
     * pending state and refuses to overwrite a newer pending request or a
     * newer terminal outcome. Returns true when state was recorded.
     */
    fun completeTerminalIfOwned(
        requestId: String,
        outcome: UpdateInstallOutcome,
        nowMs: Long,
    ): Boolean = synchronized(LOCK) {
        val pending = readPendingInternal()
        if (pending != null && pending.requestId != requestId) {
            // A newer request owns the store (or an unrelated stale entry exists).
            return false
        }
        if (pending == null) {
            val rawId = backend.getString(KEY_PENDING_REQUEST)
            if (rawId != null && rawId != requestId) return false
            if (rawId == requestId) clearPendingInternal()
        }
        val previous = readLastOutcomeInternal()
        val sameRequestAlreadyTerminal = previous != null &&
            previous.requestId == requestId &&
            previous !is UpdateInstallOutcome.UserActionPending
        if (pending == null && sameRequestAlreadyTerminal) return false
        if (pending == null && previous != null &&
            previous.requestId != requestId &&
            previous !is UpdateInstallOutcome.UserActionPending
        ) {
            // A newer request already produced its terminal outcome.
            return false
        }
        if (pending != null && pending.requestId == requestId) {
            clearPendingInternal()
        }
        saveLastOutcomeInternal(outcome)
        true
    }

    fun readLastOutcome(): UpdateInstallOutcome? = synchronized(LOCK) {
        readLastOutcomeInternal()
    }

    private fun readPendingInternal(): PendingInstallRequest? {
        val requestId = backend.getString(KEY_PENDING_REQUEST) ?: return null
        if (requestId.isEmpty()) return null
        val started = backend.getLong(KEY_STARTED_AT_MS, -1L)
        val expires = backend.getLong(KEY_EXPIRES_AT_MS, -1L)
        if (started <= 0L || expires <= started) return null
        val expectedCodeRaw = backend.getLong(KEY_EXPECTED_VERSION_CODE, -1L)
        val expectedCode = if (expectedCodeRaw > 0L) expectedCodeRaw else null
        val expectedName = backend.getString(KEY_EXPECTED_VERSION_NAME)
            ?.takeIf { it.isNotEmpty() }
        val previousRaw = backend.getLong(KEY_PREVIOUS_VERSION_CODE, -1L)
        val previous = if (previousRaw > 0L) previousRaw else null
        return PendingInstallRequest(
            requestId = requestId,
            expectedVersionCode = expectedCode,
            expectedVersionName = expectedName,
            previousVersionCode = previous,
            startedAtMs = started,
            expiresAtMs = expires,
        )
    }

    private fun clearPendingInternal() {
        backend.edit { editor ->
            editor.remove(KEY_PENDING_REQUEST)
            editor.remove(KEY_EXPECTED_VERSION_CODE)
            editor.remove(KEY_EXPECTED_VERSION_NAME)
            editor.remove(KEY_PREVIOUS_VERSION_CODE)
            editor.remove(KEY_STARTED_AT_MS)
            editor.remove(KEY_EXPIRES_AT_MS)
            editor.remove(KEY_COMMIT_PREPARED_AT_MS)
        }
    }

    private fun saveLastOutcomeInternal(outcome: UpdateInstallOutcome) {
        backend.edit { editor ->
            editor.putString(KEY_LAST_REQUEST, outcome.requestId)
            when (outcome) {
                is UpdateInstallOutcome.VerificationRejected -> {
                    editor.putString(KEY_LAST_KIND, KIND_REJECTED)
                    editor.putString(KEY_LAST_REJECTION, outcome.reason.name)
                    editor.remove(KEY_LAST_FAILURE)
                }
                is UpdateInstallOutcome.UserActionPending -> {
                    editor.putString(KEY_LAST_KIND, KIND_PENDING)
                    editor.remove(KEY_LAST_REJECTION)
                    editor.remove(KEY_LAST_FAILURE)
                }
                is UpdateInstallOutcome.InstalledVerified -> {
                    editor.putString(KEY_LAST_KIND, KIND_INSTALLED)
                    editor.putLong(KEY_LAST_VERSION_CODE, outcome.versionCode)
                    editor.putString(KEY_LAST_VERSION_NAME, outcome.versionName)
                    editor.putLong(KEY_LAST_PREVIOUS_VERSION_CODE, outcome.previousVersionCode)
                    editor.remove(KEY_LAST_REJECTION)
                    editor.remove(KEY_LAST_FAILURE)
                }
                is UpdateInstallOutcome.Failed -> {
                    editor.putString(KEY_LAST_KIND, KIND_FAILED)
                    editor.putString(KEY_LAST_FAILURE, outcome.failure.name)
                    editor.remove(KEY_LAST_REJECTION)
                }
            }
        }
    }

    private fun readLastOutcomeInternal(): UpdateInstallOutcome? {
        val requestId = backend.getString(KEY_LAST_REQUEST) ?: return null
        return when (backend.getString(KEY_LAST_KIND)) {
            KIND_REJECTED -> {
                val reason = backend.getString(KEY_LAST_REJECTION)
                    ?.let { runCatching { InstallRejection.valueOf(it) }.getOrNull() }
                    ?: return null
                UpdateInstallOutcome.VerificationRejected(requestId, reason)
            }
            KIND_PENDING -> UpdateInstallOutcome.UserActionPending(requestId)
            KIND_INSTALLED -> {
                val versionCode = backend.getLong(KEY_LAST_VERSION_CODE, -1L)
                val versionName = backend.getString(KEY_LAST_VERSION_NAME) ?: return null
                val previousVersionCode = backend.getLong(KEY_LAST_PREVIOUS_VERSION_CODE, -1L)
                if (versionCode <= 0L || previousVersionCode <= 0L) return null
                UpdateInstallOutcome.InstalledVerified(
                    requestId,
                    versionCode,
                    versionName,
                    previousVersionCode,
                )
            }
            KIND_FAILED -> {
                val failure = backend.getString(KEY_LAST_FAILURE)
                    ?.let { runCatching { InstallFailure.valueOf(it) }.getOrNull() }
                    ?: return null
                UpdateInstallOutcome.Failed(requestId, failure)
            }
            else -> null
        }
    }

    private companion object {
        val LOCK = Any()
        const val KEY_PENDING_REQUEST = "pending_request_id"
        const val KEY_EXPECTED_VERSION_CODE = "pending_expected_code"
        const val KEY_EXPECTED_VERSION_NAME = "pending_expected_name"
        const val KEY_PREVIOUS_VERSION_CODE = "pending_previous_code"
        const val KEY_STARTED_AT_MS = "pending_started_at_ms"
        const val KEY_EXPIRES_AT_MS = "pending_expires_at_ms"
        const val KEY_COMMIT_PREPARED_AT_MS = "pending_commit_prepared_at_ms"
        const val KEY_LAST_REQUEST = "last_request_id"
        const val KEY_LAST_KIND = "last_kind"
        const val KEY_LAST_REJECTION = "last_rejection"
        const val KEY_LAST_FAILURE = "last_failure"
        const val KEY_LAST_VERSION_CODE = "last_version_code"
        const val KEY_LAST_VERSION_NAME = "last_version_name"
        const val KEY_LAST_PREVIOUS_VERSION_CODE = "last_previous_code"
        const val KIND_REJECTED = "rejected"
        const val KIND_PENDING = "pending"
        const val KIND_INSTALLED = "installed"
        const val KIND_FAILED = "failed"
    }
}
