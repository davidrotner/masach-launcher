package io.github.davidrotner.masach.update.install

import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process approval gate for the single active user-confirmed install.
 *
 * An approval token is valid only while it is the active token, still within
 * its expiry, not invalidated by leaving the foreground and not already
 * committed. The transition into commit is atomic so foreground loss cannot
 * cancel a commit that has already passed every pre-commit check.
 */
internal class InstallApprovalGate {
    enum class State {
        ACTIVE,
        COMMITTING,
        COMMITTED,
        INVALIDATED,
    }

    class ApprovalToken internal constructor(
        val requestId: String,
        val expiresAtMs: Long,
    ) {
        @Volatile
        internal var state: State = State.ACTIVE
    }

    private var active: ApprovalToken? = null

    @Synchronized
    fun beginApproval(requestId: String, nowMs: Long, expiresAtMs: Long): ApprovalToken? {
        require(requestId.isNotEmpty()) { "requestId required" }
        require(nowMs > 0L && expiresAtMs > nowMs) { "Invalid approval expiry" }
        val existing = active
        if (existing != null) {
            if (existing.state == State.COMMITTING) return null
            if (existing.state == State.ACTIVE && existing.expiresAtMs > nowMs) return null
            if (existing.state == State.ACTIVE) existing.state = State.INVALIDATED
            if (existing.state == State.COMMITTED) return null
            active = null
        }
        val token = ApprovalToken(requestId, expiresAtMs)
        active = token
        return token
    }

    @Synchronized
    fun isValidForWork(token: ApprovalToken, nowMs: Long): Boolean =
        active === token &&
            token.state == State.ACTIVE &&
            token.expiresAtMs > nowMs

    @Synchronized
    fun tryBeginCommit(token: ApprovalToken, nowMs: Long): Boolean {
        if (!isValidForWork(token, nowMs)) {
            if (active === token && token.state == State.ACTIVE) {
                token.state = State.INVALIDATED
                active = null
            }
            return false
        }
        token.state = State.COMMITTING
        return true
    }

    @Synchronized
    fun markCommitted(token: ApprovalToken): Boolean {
        if (token.state != State.COMMITTING) return false
        token.state = State.COMMITTED
        if (active === token) active = null
        return true
    }

    @Synchronized
    fun releaseFailed(token: ApprovalToken) {
        if (token.state != State.COMMITTED) {
            token.state = State.INVALIDATED
        }
        if (active === token) active = null
    }

    /**
     * Invalidates the active pre-commit approval when the host leaves the
     * foreground. Returns the invalidated request id, or null when nothing
     * pre-commit was active (for example after a commit was already accepted).
     */
    @Synchronized
    fun invalidateForForegroundLoss(): String? {
        val current = active ?: return null
        if (current.state != State.ACTIVE) return null
        current.state = State.INVALIDATED
        active = null
        return current.requestId
    }

    @Synchronized
    fun invalidateExpiredRequest(requestId: String): Boolean {
        val current = active ?: return false
        if (current.requestId != requestId || current.state != State.ACTIVE) return false
        current.state = State.INVALIDATED
        active = null
        return true
    }
}

/** Ensures one terminal worker outcome is delivered at most once. */
internal class WorkerTerminalGuard {
    private val claimed = AtomicBoolean(false)

    fun claim(): Boolean = claimed.compareAndSet(false, true)
}
