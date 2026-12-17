package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingPatterns
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PairingValidation
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.moveGridIndex
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Standalone TV pairing/management state machine.
 *
 * Every local key (including physical approval) is processed synchronously on
 * the caller's context; all gateway IO is executed via [withContext] on
 * [ioDispatcher]. Console code digits live only in a fixed private buffer or a
 * redacted, zeroed command snapshot. The controller exposes no method that
 * accepts a server/phone decision or verification number.
 */
internal class PairingController(
    private val gateways: PairingGateways,
    private val tvInfo: TvVersionInfo,
    private val now: () -> Instant = { Instant.now() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onPairedStatusChanged: (paired: Boolean, roomName: String?) -> Unit = { _, _ -> },
    private val onClose: () -> Unit = {},
) {
    private val _state = MutableStateFlow<PairingUiState>(
        PairingUiState.Overview(loading = true)
    )
    val state: StateFlow<PairingUiState> = _state

    private val codeBuffer = PairingCodeBuffer()
    private val commandMutex = Mutex()
    private var pairedInfo: PairingPairedInfo? = null
    private var consoleClaimId: String? = null
    private var phoneSessionId: String? = null
    private var disposed = false
    private var operationCounter = 0L
    private var activeOperation = 0L

    fun onKey(key: PairingKey): PairingCommand? {
        if (disposed) return null
        return when (val current = _state.value) {
            is PairingUiState.Overview -> handleOverviewKey(current, key)
            is PairingUiState.ConsoleHost -> handleConsoleHostKey(current, key)
            is PairingUiState.ConsoleCode -> handleConsoleCodeKey(current, key)
            is PairingUiState.ConsoleStarting -> handleConsoleStartingKey(current, key)
            is PairingUiState.ConsolePending -> handleConsolePendingKey(current, key)
            is PairingUiState.ConsoleApproved -> handleConsoleApprovedKey(current, key)
            is PairingUiState.PhoneRole -> handlePhoneRoleKey(current, key)
            is PairingUiState.PhoneStarting -> handlePhoneStartingKey(current, key)
            is PairingUiState.PhoneSession -> handlePhoneSessionKey(current, key)
            is PairingUiState.PhoneApproval -> handlePhoneApprovalKey(current, key)
            is PairingUiState.PhoneResult -> handlePhoneResultKey(current, key)
            is PairingUiState.Grants -> handleGrantsKey(current, key)
        }
    }

    suspend fun run(command: PairingCommand) {
        if (command is PairingCommand.ClaimConsole) {
            try {
                commandMutex.withLock {
                    if (!disposed) runClaimConsole(command)
                }
            } finally {
                command.code.fill('\u0000')
            }
            return
        }
        if (disposed) return
        commandMutex.withLock {
            if (disposed) return
            when (command) {
                PairingCommand.RefreshOverview -> runRefreshOverview()
                PairingCommand.PollConsoleClaim -> runPollConsoleClaim()
                PairingCommand.CancelConsoleClaim -> runCancelConsoleClaim()
                is PairingCommand.CreatePhoneSession -> runCreatePhoneSession(command)
                PairingCommand.PollPhoneSession -> runPollPhoneSession()
                PairingCommand.CancelPhoneSession -> runCancelPhoneSession()
                PairingCommand.ApprovePhysical -> runPhysicalDecision(approve = true)
                PairingCommand.RejectPhysical -> runPhysicalDecision(approve = false)
                PairingCommand.LoadGrants -> runLoadGrants()
                is PairingCommand.RevokeGrant -> runRevokeGrant(command.grantId)
                PairingCommand.Unpair -> runUnpair()
                is PairingCommand.ClaimConsole -> Unit
            }
        }
    }

    /**
     * Periodic local expiry/countdown step. Cheap enough to call every ~500ms;
     * no network is performed unless an expired claim/session needs cleanup.
     */
    suspend fun tick() {
        if (disposed) return
        commandMutex.withLock {
            if (disposed) return
            when (val current = _state.value) {
                is PairingUiState.ConsolePending -> {
                    if (!current.cancelling && !current.expiresAt.isAfter(now())) {
                        val claimId = consoleClaimId
                        consoleClaimId = null
                        withContext(ioDispatcher) {
                            if (claimId != null) {
                                runCatching { gateways.console.cancelClaim(claimId) }
                            }
                        }
                        if (!disposed && _state.value is PairingUiState.ConsolePending) {
                            _state.value = PairingUiState.ConsoleHost(
                                draft = current.hostInput,
                                message = PairingMessage.error(
                                    PairingErrorText.of(PairingFailureReason.CLAIM_EXPIRED)
                                ),
                            )
                        }
                    }
                }
                is PairingUiState.PhoneSession -> {
                    if (!current.cancelling && !current.session.expiresAt.isAfter(now())) {
                        expirePhoneSessionLocked(current)
                    }
                }
                is PairingUiState.PhoneApproval -> {
                    if (!current.submitting && !current.approval.deadline.isAfter(now())) {
                        withContext(ioDispatcher) {
                            runCatching { gateways.phone.expireApprovalIfNeeded() }
                        }
                        val sessionId = phoneSessionId
                        phoneSessionId = null
                        withContext(ioDispatcher) {
                            if (sessionId != null) {
                                runCatching { gateways.phone.discardSession(sessionId) }
                            }
                        }
                        if (!disposed) {
                            _state.value = PairingUiState.PhoneResult(
                                PhoneOutcome.Expired(PhoneExpiryStage.Approval, current.approval.role)
                            )
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    /** Irreversible best-effort cleanup when the screen leaves composition. */
    fun dispose() {
        if (disposed) return
        disposed = true
        cancelOperation()
        codeBuffer.clear()
        consoleClaimId = null
        phoneSessionId = null
        // Pending Keystore key deletion is IO; run it on the injected IO
        // dispatcher (with Unconfined test dispatchers it still completes
        // synchronously before dispose returns).
        CoroutineScope(SupervisorJob() + ioDispatcher).launch {
            runCatching { gateways.console.cleanup() }
        }
        // Phone cleanup only discards local session state and may notify the
        // Home approval hook, so it stays on the caller/UI context.
        runCatching { gateways.phone.cleanup() }
    }

    // -----------------------------------------------------------------------
    // Key handling (pure local transitions; commands returned to the screen)
    // -----------------------------------------------------------------------

    private fun handleOverviewKey(
        current: PairingUiState.Overview,
        key: PairingKey,
    ): PairingCommand? {
        if (key == PairingKey.Back) {
            onClose()
            return null
        }
        if (current.loading) return null
        val actions = overviewActions(current.paired)
        val focus = current.focusAction.coerceIn(0, actions.lastIndex)
        return when (key) {
            PairingKey.Left, PairingKey.Right -> {
                val direction = if (key == PairingKey.Left) NavDirection.Left else NavDirection.Right
                val next = moveGridIndex(
                    index = focus,
                    count = actions.size,
                    columns = actions.size,
                    direction = direction,
                    rtl = true,
                )
                _state.value = current.copy(focusAction = next)
                null
            }
            PairingKey.Up, PairingKey.Down -> {
                val step = if (key == PairingKey.Down) 1 else -1
                _state.value = current.copy(focusAction = (focus + step).coerceIn(0, actions.lastIndex))
                null
            }
            PairingKey.Back -> null
            PairingKey.Ok -> {
                when (actions[focus]) {
                    OverviewAction.CONSOLE_PAIRING -> {
                        codeBuffer.clear()
                        _state.value = PairingUiState.ConsoleHost()
                        null
                    }
                    OverviewAction.PHONE_PAIRING -> {
                        if (pairedInfo == null) {
                            _state.value = current.copy(
                                message = PairingMessage.error(
                                    "יש לצמד את הטלוויזיה לקונסולה לפני חיבור טלפון."
                                )
                            )
                        } else {
                            _state.value = PairingUiState.PhoneRole()
                        }
                        null
                    }
                    OverviewAction.GRANTS_AND_UNPAIR -> {
                        val paired = pairedInfo
                        if (paired == null) {
                            _state.value = current.copy(
                                message = PairingMessage.error("הטלוויזיה אינה מצומדת כרגע.")
                            )
                            null
                        } else {
                            _state.value = PairingUiState.Grants(
                                paired = paired,
                                loading = true,
                                focus = GrantsFocus(GrantsArea.Actions, 0),
                            )
                            PairingCommand.LoadGrants
                        }
                    }
                }
            }
        }
    }

    private fun handleConsoleHostKey(
        current: PairingUiState.ConsoleHost,
        key: PairingKey,
    ): PairingCommand? {
        return when (key) {
            PairingKey.Back -> {
                codeBuffer.clear()
                _state.value = overviewState()
                null
            }
            PairingKey.Up, PairingKey.Down, PairingKey.Left, PairingKey.Right -> {
                _state.value = current.copy(focus = moveHostFocus(current.focus, key))
                null
            }
            PairingKey.Ok -> {
                when (val item = hostKeyAt(current.focus)) {
                    is HostKey.Char -> {
                        if (current.draft.length < MAX_HUB_HOST_LENGTH) {
                            _state.value = current.copy(
                                draft = current.draft + item.value,
                                message = null,
                            )
                        }
                        null
                    }
                    is HostKey.Action -> when (item.action) {
                        HostAction.Backspace -> {
                            _state.value = current.copy(
                                draft = current.draft.dropLast(1),
                                message = null,
                            )
                            null
                        }
                        HostAction.Clear -> {
                            _state.value = current.copy(draft = "", message = null)
                            null
                        }
                        HostAction.Cancel -> {
                            codeBuffer.clear()
                            _state.value = overviewState()
                            null
                        }
                        HostAction.Submit -> submitHost(current)
                    }
                    null -> null
                }
            }
        }
    }

    private fun submitHost(current: PairingUiState.ConsoleHost): PairingCommand? {
        if (current.draft.isBlank()) {
            _state.value = current.copy(message = PairingMessage.error("יש להזין שם שרת."))
            return null
        }
        val normalized = try {
            normalizeHubOrigin(current.draft)
        } catch (e: PairingException) {
            _state.value = current.copy(
                message = PairingMessage.error(
                    PairingErrorText.fromThrowable(e, "שם השרת אינו תקין.")
                )
            )
            return null
        } catch (_: RuntimeException) {
            _state.value = current.copy(message = PairingMessage.error("שם השרת אינו תקין."))
            return null
        }
        val displayHost = hubDisplayHost(normalized)
        codeBuffer.clear()
        _state.value = PairingUiState.ConsoleCode(
            hostInput = displayHost,
            serverBaseUrl = normalized,
            focus = GridFocus(0, 0),
            codeLength = 0,
        )
        return null
    }

    private fun handleConsoleCodeKey(
        current: PairingUiState.ConsoleCode,
        key: PairingKey,
    ): PairingCommand? {
        return when (key) {
            PairingKey.Back -> {
                codeBuffer.clear()
                _state.value = PairingUiState.ConsoleHost(draft = current.hostInput)
                null
            }
            PairingKey.Up, PairingKey.Down, PairingKey.Left, PairingKey.Right -> {
                _state.value = current.copy(focus = moveCodeFocus(current.focus, key))
                null
            }
            PairingKey.Ok -> when (val item = codeKeyAt(current.focus)) {
                is CodeKey.Digit -> {
                    if (codeBuffer.appendDigit(item.value[0])) {
                        _state.value = current.copy(
                            codeLength = codeBuffer.length,
                            message = null,
                        )
                    }
                    null
                }
                is CodeKey.Action -> when (item.action) {
                    CodeAction.Backspace -> {
                        codeBuffer.backspace()
                        _state.value = current.copy(
                            codeLength = codeBuffer.length,
                            message = null,
                        )
                        null
                    }
                    CodeAction.Clear -> {
                        codeBuffer.clear()
                        _state.value = current.copy(codeLength = 0, message = null)
                        null
                    }
                    CodeAction.Cancel -> {
                        codeBuffer.clear()
                        _state.value = PairingUiState.ConsoleHost(draft = current.hostInput)
                        null
                    }
                    CodeAction.Submit -> {
                        if (codeBuffer.length != CONSOLE_CODE_LENGTH) {
                            _state.value = current.copy(
                                message = PairingMessage.error("יש להזין קוד בן 8 ספרות.")
                            )
                            null
                        } else {
                            val snapshot = codeBuffer.copyChars()
                            codeBuffer.clear()
                            val operationId = beginOperation()
                            _state.value = PairingUiState.ConsoleStarting(
                                hostInput = current.hostInput,
                                serverBaseUrl = current.serverBaseUrl,
                            )
                            PairingCommand.ClaimConsole(
                                hostInput = current.hostInput,
                                serverBaseUrl = current.serverBaseUrl,
                                code = snapshot,
                                operationId = operationId,
                            )
                        }
                    }
                }
                null -> null
            }
        }
    }

    private fun handleConsoleStartingKey(
        current: PairingUiState.ConsoleStarting,
        key: PairingKey,
    ): PairingCommand? {
        if (key != PairingKey.Back) return null
        cancelOperation()
        _state.value = PairingUiState.ConsoleHost(
            draft = current.hostInput,
            message = PairingMessage.info("הצימוד בוטל. לא נוצרה הרשאה."),
        )
        return null
    }

    private fun handleConsolePendingKey(
        current: PairingUiState.ConsolePending,
        key: PairingKey,
    ): PairingCommand? {
        if (key != PairingKey.Back || current.cancelling) return null
        _state.value = current.copy(cancelling = true, message = null)
        return PairingCommand.CancelConsoleClaim
    }

    private fun handleConsoleApprovedKey(
        current: PairingUiState.ConsoleApproved,
        key: PairingKey,
    ): PairingCommand? {
        if (key == PairingKey.Ok || key == PairingKey.Back) {
            _state.value = overviewState()
        }
        return null
    }

    private fun handlePhoneRoleKey(
        current: PairingUiState.PhoneRole,
        key: PairingKey,
    ): PairingCommand? {
        return when (key) {
            PairingKey.Back -> {
                _state.value = overviewState()
                null
            }
            PairingKey.Left, PairingKey.Right -> {
                val index = PAIRING_ROLES.indexOf(current.selectedRole).coerceAtLeast(0)
                val direction = if (key == PairingKey.Left) NavDirection.Left else NavDirection.Right
                val next = moveGridIndex(
                    index = index,
                    count = PAIRING_ROLES.size,
                    columns = PAIRING_ROLES.size,
                    direction = direction,
                    rtl = true,
                )
                _state.value = current.copy(
                    selectedRole = PAIRING_ROLES[next],
                    message = null,
                )
                null
            }
            PairingKey.Up, PairingKey.Down -> null
            PairingKey.Ok -> {
                val role = current.selectedRole
                val operationId = beginOperation()
                _state.value = PairingUiState.PhoneStarting(role)
                PairingCommand.CreatePhoneSession(role, operationId)
            }
        }
    }

    private fun handlePhoneStartingKey(
        current: PairingUiState.PhoneStarting,
        key: PairingKey,
    ): PairingCommand? {
        if (key != PairingKey.Back) return null
        cancelOperation()
        _state.value = PairingUiState.PhoneRole(
            selectedRole = current.role,
            message = PairingMessage.info("יצירת קוד הצימוד בוטלה. לא נוצר קוד."),
        )
        return null
    }

    private fun handlePhoneSessionKey(
        current: PairingUiState.PhoneSession,
        key: PairingKey,
    ): PairingCommand? {
        if (key != PairingKey.Back || current.cancelling) return null
        _state.value = current.copy(cancelling = true, message = null)
        return PairingCommand.CancelPhoneSession
    }

    private fun handlePhoneApprovalKey(
        current: PairingUiState.PhoneApproval,
        key: PairingKey,
    ): PairingCommand? {
        if (current.submitting) return null
        return when (key) {
            PairingKey.Left, PairingKey.Right -> {
                val direction = if (key == PairingKey.Left) NavDirection.Left else NavDirection.Right
                val next = moveGridIndex(
                    index = current.focusedDecision,
                    count = 2,
                    columns = 2,
                    direction = direction,
                    rtl = true,
                )
                _state.value = current.copy(focusedDecision = next)
                null
            }
            PairingKey.Up, PairingKey.Down -> null
            PairingKey.Back -> {
                _state.value = current.copy(submitting = true)
                PairingCommand.RejectPhysical
            }
            PairingKey.Ok -> {
                val approve = current.focusedDecision == 0
                _state.value = current.copy(submitting = true)
                if (approve) PairingCommand.ApprovePhysical else PairingCommand.RejectPhysical
            }
        }
    }

    private fun handlePhoneResultKey(
        current: PairingUiState.PhoneResult,
        key: PairingKey,
    ): PairingCommand? {
        if (key == PairingKey.Ok || key == PairingKey.Back) {
            _state.value = overviewState()
        }
        return null
    }

    private fun handleGrantsKey(
        current: PairingUiState.Grants,
        key: PairingKey,
    ): PairingCommand? {
        if (current.busy) return null
        val confirm = current.confirm
        if (confirm != null) return handleGrantsConfirmKey(current, confirm, key)
        if (key == PairingKey.Back) {
            _state.value = overviewState()
            return null
        }
        if (current.loading) return null
        val active = current.activeGrants
        return when (current.focus.area) {
            GrantsArea.Grants -> {
                val index = current.focus.index.coerceIn(0, (active.size - 1).coerceAtLeast(0))
                when (key) {
                    PairingKey.Up -> {
                        if (index > 0) {
                            _state.value = current.copy(focus = current.focus.copy(index = index - 1))
                        }
                        null
                    }
                    PairingKey.Down -> {
                        if (active.isNotEmpty() && index < active.lastIndex) {
                            _state.value = current.copy(focus = current.focus.copy(index = index + 1))
                        } else {
                            _state.value = current.copy(focus = GrantsFocus(GrantsArea.Actions, 0))
                        }
                        null
                    }
                    PairingKey.Left, PairingKey.Right -> null
                    PairingKey.Ok -> {
                        if (index in active.indices) {
                            val grant = active[index]
                            _state.value = current.copy(
                                confirm = GrantsConfirm(
                                    kind = GrantsConfirmKind.Revoke(
                                        grantId = grant.grantId,
                                        role = grant.role,
                                        roomName = grant.roomName,
                                    ),
                                    focus = 1,
                                ),
                                message = null,
                            )
                        }
                        null
                    }
                    PairingKey.Back -> null
                }
            }
            GrantsArea.Actions -> {
                val actionIndex = current.focus.index.coerceIn(0, GRANT_ACTIONS.lastIndex)
                when (key) {
                    PairingKey.Left, PairingKey.Right -> {
                        val direction = if (key == PairingKey.Left) NavDirection.Left else NavDirection.Right
                        val next = moveGridIndex(
                            index = actionIndex,
                            count = GRANT_ACTIONS.size,
                            columns = GRANT_ACTIONS.size,
                            direction = direction,
                            rtl = true,
                        )
                        _state.value = current.copy(
                            focus = GrantsFocus(GrantsArea.Actions, next)
                        )
                        null
                    }
                    PairingKey.Up -> {
                        if (active.isNotEmpty()) {
                            _state.value = current.copy(
                                focus = GrantsFocus(GrantsArea.Grants, active.lastIndex)
                            )
                        }
                        null
                    }
                    PairingKey.Down -> null
                    PairingKey.Ok -> when (GRANT_ACTIONS[actionIndex]) {
                        GrantAction.Refresh -> {
                            _state.value = current.copy(
                                loading = true,
                                focus = GrantsFocus(GrantsArea.Actions, actionIndex),
                                message = null,
                            )
                            PairingCommand.LoadGrants
                        }
                        GrantAction.Unpair -> {
                            _state.value = current.copy(
                                confirm = GrantsConfirm(GrantsConfirmKind.Unpair, focus = 1),
                                message = null,
                            )
                            null
                        }
                        GrantAction.Back -> {
                            _state.value = overviewState()
                            null
                        }
                    }
                    PairingKey.Back -> null
                }
            }
        }
    }

    private fun handleGrantsConfirmKey(
        current: PairingUiState.Grants,
        confirm: GrantsConfirm,
        key: PairingKey,
    ): PairingCommand? {
        return when (key) {
            PairingKey.Back -> {
                _state.value = current.copy(confirm = null, message = null)
                null
            }
            PairingKey.Left, PairingKey.Right -> {
                val direction = if (key == PairingKey.Left) NavDirection.Left else NavDirection.Right
                val next = moveGridIndex(
                    index = confirm.focus,
                    count = 2,
                    columns = 2,
                    direction = direction,
                    rtl = true,
                )
                _state.value = current.copy(confirm = confirm.copy(focus = next))
                null
            }
            PairingKey.Up, PairingKey.Down -> null
            PairingKey.Ok -> {
                if (confirm.focus == 1) {
                    _state.value = current.copy(confirm = null, message = null)
                    null
                } else {
                    when (val kind = confirm.kind) {
                        is GrantsConfirmKind.Revoke -> {
                            _state.value = current.copy(
                                confirm = null,
                                busy = true,
                                message = null,
                            )
                            PairingCommand.RevokeGrant(kind.grantId)
                        }
                        GrantsConfirmKind.Unpair -> {
                            _state.value = current.copy(
                                confirm = null,
                                busy = true,
                                message = null,
                            )
                            PairingCommand.Unpair
                        }
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Async operations
    // -----------------------------------------------------------------------

    private suspend fun runRefreshOverview() {
        val result = try {
            Result.success(withContext(ioDispatcher) { gateways.repository.loadCurrent() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        if (disposed) return
        val current = _state.value
        result.onSuccess { info ->
            pairedInfo = info
            if (current is PairingUiState.Overview) {
                _state.value = current.copy(
                    paired = info,
                    loading = false,
                    focusAction = 0,
                    message = null,
                )
            }
            onPairedStatusChanged(info != null, info?.roomName)
        }.onFailure { error ->
            if (current is PairingUiState.Overview) {
                _state.value = current.copy(
                    paired = null,
                    loading = false,
                    focusAction = 0,
                    message = PairingMessage.error(
                        PairingErrorText.fromThrowable(
                            error,
                            "לא ניתן לקרוא את מצב הצימוד המקומי. לא בוצע שינוי.",
                        )
                    ),
                )
            }
        }
    }

    private suspend fun runClaimConsole(command: PairingCommand.ClaimConsole) {
        try {
            val code = String(command.code)
            val info = withContext(ioDispatcher) {
                gateways.console.startClaim(command.serverBaseUrl, code, tvInfo)
            }
            val stillActive = !disposed &&
                activeOperation == command.operationId &&
                _state.value is PairingUiState.ConsoleStarting
            if (!stillActive) {
                withContext(ioDispatcher) {
                    runCatching { gateways.console.cancelClaim(info.claimId) }
                }
                return
            }
            consoleClaimId = info.claimId
            _state.value = PairingUiState.ConsolePending(
                hostInput = command.hostInput,
                serverBaseUrl = command.serverBaseUrl,
                verificationNumber = info.verificationNumber,
                expiresAt = info.expiresAt,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!disposed && activeOperation == command.operationId &&
                _state.value is PairingUiState.ConsoleStarting
            ) {
                _state.value = PairingUiState.ConsoleHost(
                    draft = command.hostInput,
                    message = PairingMessage.error(
                        PairingErrorText.fromThrowable(
                            e,
                            "לא ניתן להתחיל צימוד לקונסולה. לא נוצרה הרשאה.",
                        )
                    ),
                )
            }
        } finally {
            command.code.fill('\u0000')
        }
    }

    private suspend fun runPollConsoleClaim() {
        val current = _state.value as? PairingUiState.ConsolePending ?: return
        val claimId = consoleClaimId ?: return
        if (!current.expiresAt.isAfter(now())) {
            expireConsolePending(current, claimId)
            return
        }
        val result = try {
            withContext(ioDispatcher) { gateways.console.pollClaim(claimId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (disposed) return
            val latest = _state.value as? PairingUiState.ConsolePending ?: return
            if (claimId != consoleClaimId) return
            withContext(ioDispatcher) {
                runCatching { gateways.console.cancelClaim(claimId) }
            }
            consoleClaimId = null
            _state.value = if (latest.cancelling) {
                PairingUiState.ConsoleHost(
                    draft = latest.hostInput,
                    message = PairingMessage.info("הצימוד בוטל. לא נוצרה הרשאה."),
                )
            } else {
                PairingUiState.ConsoleHost(
                    draft = latest.hostInput,
                    message = PairingMessage.error(
                        PairingErrorText.fromThrowable(
                            e,
                            "בדיקת הצימוד נכשלה. לא נוצרה הרשאה.",
                        )
                    ),
                )
            }
            return
        }
        if (disposed) {
            if (result is PairingConsolePoll.Approved) {
                withContext(ioDispatcher) {
                    runCatching { gateways.console.cancelClaim(claimId) }
                }
            }
            return
        }
        val latest = _state.value as? PairingUiState.ConsolePending ?: return
        if (claimId != consoleClaimId) return
        if (latest.cancelling) {
            if (result is PairingConsolePoll.Approved) {
                withContext(ioDispatcher) {
                    runCatching { gateways.console.cancelClaim(claimId) }
                }
                consoleClaimId = null
            }
            return
        }
        when (result) {
            is PairingConsolePoll.Pending -> {
                val invalidPending = result.expiresAt.isAfter(latest.expiresAt) ||
                    result.verificationNumber != latest.verificationNumber
                if (invalidPending) {
                    withContext(ioDispatcher) {
                        runCatching { gateways.console.cancelClaim(claimId) }
                    }
                    consoleClaimId = null
                    _state.value = PairingUiState.ConsoleHost(
                        draft = latest.hostInput,
                        message = PairingMessage.error(
                            PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE)
                        ),
                    )
                } else {
                    _state.value = latest.copy(
                        verificationNumber = result.verificationNumber,
                        expiresAt = result.expiresAt,
                        message = null,
                    )
                }
            }
            PairingConsolePoll.Approved -> {
                try {
                    val info = withContext(ioDispatcher) {
                        gateways.console.completeClaim(claimId)
                    }
                    consoleClaimId = null
                    pairedInfo = info
                    _state.value = PairingUiState.ConsoleApproved(info)
                    onPairedStatusChanged(true, info.roomName)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    withContext(ioDispatcher) {
                        runCatching { gateways.console.cancelClaim(claimId) }
                    }
                    consoleClaimId = null
                    val stateNow = _state.value
                    if (!disposed && stateNow is PairingUiState.ConsolePending) {
                        _state.value = PairingUiState.ConsoleHost(
                            draft = stateNow.hostInput,
                            message = PairingMessage.error(
                                PairingErrorText.fromThrowable(
                                    e,
                                    "שמירת הצימוד נכשלה. לא נוצרה הרשאה.",
                                )
                            ),
                        )
                    }
                }
            }
            PairingConsolePoll.Rejected -> {
                consoleClaimId = null
                _state.value = PairingUiState.ConsoleHost(
                    draft = latest.hostInput,
                    message = PairingMessage.error(
                        PairingErrorText.of(PairingFailureReason.CLAIM_REJECTED)
                    ),
                )
            }
            PairingConsolePoll.Expired -> {
                consoleClaimId = null
                _state.value = PairingUiState.ConsoleHost(
                    draft = latest.hostInput,
                    message = PairingMessage.error(
                        PairingErrorText.of(PairingFailureReason.CLAIM_EXPIRED)
                    ),
                )
            }
            PairingConsolePoll.Consumed -> {
                consoleClaimId = null
                _state.value = PairingUiState.ConsoleHost(
                    draft = latest.hostInput,
                    message = PairingMessage.error(
                        PairingErrorText.of(PairingFailureReason.CLAIM_CONSUMED)
                    ),
                )
            }
        }
    }

    private suspend fun runCancelConsoleClaim() {
        val latest = _state.value as? PairingUiState.ConsolePending
        val claimId = consoleClaimId
        consoleClaimId = null
        withContext(ioDispatcher) {
            if (claimId != null) runCatching { gateways.console.cancelClaim(claimId) }
        }
        if (!disposed && latest != null && latest.cancelling) {
            _state.value = PairingUiState.ConsoleHost(
                draft = latest.hostInput,
                message = PairingMessage.info("הצימוד בוטל. לא נוצרה הרשאה."),
            )
        }
    }

    private suspend fun expireConsolePending(
        current: PairingUiState.ConsolePending,
        claimId: String,
    ) {
        consoleClaimId = null
        withContext(ioDispatcher) {
            runCatching { gateways.console.cancelClaim(claimId) }
        }
        if (!disposed && _state.value is PairingUiState.ConsolePending) {
            _state.value = PairingUiState.ConsoleHost(
                draft = current.hostInput,
                message = PairingMessage.error(
                    PairingErrorText.of(PairingFailureReason.CLAIM_EXPIRED)
                ),
            )
        }
    }

    private suspend fun runCreatePhoneSession(command: PairingCommand.CreatePhoneSession) {
        val view = try {
            withContext(ioDispatcher) { gateways.phone.createSession(command.role) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!disposed && activeOperation == command.operationId &&
                _state.value is PairingUiState.PhoneStarting
            ) {
                _state.value = PairingUiState.PhoneRole(
                    selectedRole = command.role,
                    message = PairingMessage.error(
                        PairingErrorText.fromThrowable(
                            e,
                            "לא ניתן ליצור קוד צימוד לטלפון. לא נוצר קוד.",
                        )
                    ),
                )
            }
            return
        }
        val stillStarting = !disposed &&
            activeOperation == command.operationId &&
            _state.value is PairingUiState.PhoneStarting
        val validationError = validatePhoneSessionView(view, command.role)
        if (validationError != null) {
            withContext(ioDispatcher) {
                runCatching { gateways.phone.discardSession(view.pairingSessionId) }
            }
            if (stillStarting) {
                _state.value = PairingUiState.PhoneRole(
                    selectedRole = command.role,
                    message = PairingMessage.error(
                        PairingErrorText.of(validationError)
                    ),
                )
            }
            return
        }
        if (!stillStarting) {
            withContext(ioDispatcher) {
                runCatching { gateways.phone.discardSession(view.pairingSessionId) }
            }
            return
        }
        phoneSessionId = view.pairingSessionId
        _state.value = PairingUiState.PhoneSession(session = view)
    }

    private fun validatePhoneSessionView(
        view: PhoneSessionView,
        requestedRole: PairingRole,
    ): PairingFailureReason? {
        return try {
            if (view.role != requestedRole ||
                !PairingPatterns.OPAQUE_ID.matches(view.pairingSessionId) ||
                !PairingPatterns.OPAQUE_ID.matches(view.roomId) ||
                !PairingPatterns.PAIRING_CODE.matches(view.code) ||
                !PairingPatterns.VERIFICATION_NUMBER.matches(view.verificationNumber)
            ) {
                return PairingFailureReason.INVALID_RESPONSE
            }
            PairingValidation.requireRoomName(view.roomName)
            validateFixedPairUrl(view.fixedUrl)
            if (!view.expiresAt.isAfter(view.receivedAt)) {
                return PairingFailureReason.CLAIM_EXPIRED
            }
            null
        } catch (e: PairingException) {
            e.reason
        } catch (_: IllegalArgumentException) {
            PairingFailureReason.INVALID_RESPONSE
        }
    }

    private suspend fun runPollPhoneSession() {
        val current = _state.value as? PairingUiState.PhoneSession ?: return
        val sessionId = phoneSessionId ?: return
        if (current.cancelling) return
        if (!current.session.expiresAt.isAfter(now())) {
            expirePhoneSessionLocked(current)
            return
        }
        val status = try {
            withContext(ioDispatcher) { gateways.phone.getSessionStatus(sessionId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (disposed) return
            val latest = _state.value as? PairingUiState.PhoneSession ?: return
            if (sessionId != phoneSessionId || latest.cancelling) return
            phoneSessionId = null
            withContext(ioDispatcher) {
                runCatching { gateways.phone.discardSession(sessionId) }
            }
            if (!disposed) {
                _state.value = PairingUiState.PhoneResult(
                    PhoneOutcome.Failed(
                        PairingErrorText.fromThrowable(
                            e,
                            "בדיקת מצב קוד הצימוד נכשלה. לא נוצרה הרשאה.",
                        )
                    )
                )
            }
            return
        }
        if (disposed) return
        val latest = _state.value as? PairingUiState.PhoneSession ?: return
        if (sessionId != phoneSessionId || latest.cancelling) return
        if (status.pairingSessionId != sessionId) {
            failPhoneSession(
                sessionId,
                PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE),
            )
            return
        }
        if (!status.isOpen) {
            phoneSessionId = null
            withContext(ioDispatcher) {
                runCatching { gateways.phone.discardSession(sessionId) }
            }
            if (!disposed) {
                _state.value = PairingUiState.PhoneResult(
                    PhoneOutcome.Closed(status.status, latest.session.role)
                )
            }
            return
        }
        if (!status.expiresAt.isAfter(now())) {
            expirePhoneSessionLocked(latest)
            return
        }
        val boundedExpiry = minOf(latest.session.expiresAt, status.expiresAt)
        if (status.claims.isEmpty()) {
            _state.value = latest.copy(
                session = latest.session.copy(expiresAt = boundedExpiry),
                message = null,
            )
            return
        }
        val claim = status.claims.first()
        val claimValid = claim.requestedRole == latest.session.role &&
            claim.roomId == latest.session.roomId &&
            claim.roomName == latest.session.roomName &&
            claim.verificationNumber == latest.session.verificationNumber &&
            PairingPatterns.OPAQUE_ID.matches(claim.claimId)
        if (!claimValid) {
            failPhoneSession(
                sessionId,
                PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE),
            )
            return
        }
        if (!claim.expiresAt.isAfter(now())) {
            failPhoneSession(
                sessionId,
                PairingErrorText.of(PairingFailureReason.CLAIM_EXPIRED),
            )
            return
        }
        val approval = try {
            // Purely local call: the real sessions state machine invokes the
            // Home approval hook synchronously before this returns.
            gateways.phone.presentForPhysicalApproval(sessionId, claim.claimId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (disposed) return
            phoneSessionId = null
            withContext(ioDispatcher) {
                runCatching { gateways.phone.discardSession(sessionId) }
            }
            if (!disposed) {
                _state.value = PairingUiState.PhoneResult(
                    PhoneOutcome.Failed(
                        PairingErrorText.fromThrowable(
                            e,
                            "לא ניתן להציג את חלון האישור הפיזי. לא נוצרה הרשאה.",
                        )
                    )
                )
            }
            return
        }
        val approvalValid = approval.claimId == claim.claimId &&
            approval.sessionId == sessionId &&
            approval.roomName == latest.session.roomName &&
            approval.role == latest.session.role &&
            approval.verificationNumber == latest.session.verificationNumber &&
            approval.deadline.isAfter(approval.openedAt)
        if (!approvalValid) {
            withContext(ioDispatcher) {
                runCatching { gateways.phone.dismissLocalApproval() }
                runCatching { gateways.phone.discardSession(sessionId) }
            }
            phoneSessionId = null
            if (!disposed) {
                _state.value = PairingUiState.PhoneResult(
                    PhoneOutcome.Failed(
                        PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE)
                    )
                )
            }
            return
        }
        _state.value = PairingUiState.PhoneApproval(
            approval = approval,
            focusedDecision = 0,
            submitting = true,
        )
        // Owner decision (2026-12-17): the session was opened on this TV by the
        // person holding the remote, and the phone confirms by tapping Connect
        // after scanning. No second confirmation on the TV.
        runPhysicalDecision(approve = true)
    }

    private suspend fun expirePhoneSessionLocked(current: PairingUiState.PhoneSession) {
        val sessionId = phoneSessionId
        phoneSessionId = null
        withContext(ioDispatcher) {
            if (sessionId != null) {
                runCatching { gateways.phone.discardSession(sessionId) }
            }
        }
        if (!disposed) {
            _state.value = PairingUiState.PhoneResult(
                PhoneOutcome.Expired(PhoneExpiryStage.Code, current.session.role)
            )
        }
    }

    private suspend fun failPhoneSession(sessionId: String, text: String) {
        phoneSessionId = null
        withContext(ioDispatcher) {
            runCatching { gateways.phone.discardSession(sessionId) }
        }
        if (!disposed) {
            _state.value = PairingUiState.PhoneResult(PhoneOutcome.Failed(text))
        }
    }

    private suspend fun runCancelPhoneSession() {
        val latest = _state.value as? PairingUiState.PhoneSession
        val sessionId = phoneSessionId
        phoneSessionId = null
        withContext(ioDispatcher) {
            if (sessionId != null) {
                runCatching { gateways.phone.discardSession(sessionId) }
            }
        }
        if (!disposed && latest != null && latest.cancelling) {
            _state.value = PairingUiState.PhoneResult(
                PhoneOutcome.Cancelled(latest.session.role)
            )
        }
    }

    private suspend fun runPhysicalDecision(approve: Boolean) {
        val current = _state.value as? PairingUiState.PhoneApproval ?: return
        if (!current.approval.deadline.isAfter(now())) {
            withContext(ioDispatcher) {
                runCatching { gateways.phone.expireApprovalIfNeeded() }
            }
            val sessionId = phoneSessionId
            phoneSessionId = null
            withContext(ioDispatcher) {
                if (sessionId != null) {
                    runCatching { gateways.phone.discardSession(sessionId) }
                }
            }
            if (!disposed) {
                _state.value = PairingUiState.PhoneResult(
                    PhoneOutcome.Expired(PhoneExpiryStage.Approval, current.approval.role)
                )
            }
            return
        }
        val event = if (approve) PhysicalRemoteEvent.OK else PhysicalRemoteEvent.BACK
        val result = try {
            withContext(ioDispatcher) { gateways.phone.onPhysicalRemoteEvent(event) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val sessionId = phoneSessionId
            phoneSessionId = null
            withContext(ioDispatcher) {
                if (sessionId != null) {
                    runCatching { gateways.phone.discardSession(sessionId) }
                }
            }
            if (!disposed) {
                _state.value = PairingUiState.PhoneResult(
                    PhoneOutcome.Failed(
                        PairingErrorText.fromThrowable(
                            e,
                            "שליחת ההחלטה לא הושלמה. לא מנסים שוב אוטומטית.",
                        )
                    )
                )
            }
            return
        }
        val sessionId = phoneSessionId
        phoneSessionId = null
        withContext(ioDispatcher) {
            if (sessionId != null) {
                runCatching { gateways.phone.discardSession(sessionId) }
            }
        }
        if (disposed) return
        val consistent = result.claimId == current.approval.claimId &&
            result.approved == approve &&
            ((approve && result.status == "approved") || (!approve && result.status == "rejected"))
        _state.value = if (!consistent) {
            PairingUiState.PhoneResult(
                PhoneOutcome.Failed(PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE))
            )
        } else if (result.approved) {
            PairingUiState.PhoneResult(
                PhoneOutcome.Approved(current.approval.roomName, current.approval.role)
            )
        } else {
            PairingUiState.PhoneResult(
                PhoneOutcome.Rejected(current.approval.roomName, current.approval.role)
            )
        }
    }

    private suspend fun runLoadGrants() {
        val result = try {
            Result.success(withContext(ioDispatcher) { gateways.grants.listGrants() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        if (disposed) return
        val current = _state.value as? PairingUiState.Grants ?: return
        result.onSuccess { grants ->
            val valid = grants.size <= 128 &&
                grants.map { it.grantId }.toSet().size == grants.size
            if (!valid) {
                _state.value = current.copy(
                    grants = emptyList(),
                    loading = false,
                    focus = GrantsFocus(GrantsArea.Actions, 0),
                    message = PairingMessage.error(
                        PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE)
                    ),
                )
                return
            }
            val active = grants.filter { it.active }
            _state.value = current.copy(
                grants = grants,
                loading = false,
                focus = normalizeGrantsFocus(current.focus, active.size),
                message = null,
            )
        }.onFailure { error ->
            _state.value = current.copy(
                grants = emptyList(),
                loading = false,
                focus = GrantsFocus(GrantsArea.Actions, 0),
                message = PairingMessage.error(
                    PairingErrorText.fromThrowable(
                        error,
                        "לא ניתן לטעון את רשימת ההרשאות מהשרת. ניתוק מקומי עדיין אפשרי.",
                    )
                ),
            )
        }
    }

    private suspend fun runRevokeGrant(grantId: String) {
        val result = try {
            Result.success(withContext(ioDispatcher) { gateways.grants.revokeGrant(grantId) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        if (disposed) return
        val current = _state.value as? PairingUiState.Grants ?: return
        result.onSuccess { revocation ->
            if (revocation.grantId != grantId) {
                _state.value = current.copy(
                    busy = false,
                    message = PairingMessage.error(
                        PairingErrorText.of(PairingFailureReason.INVALID_RESPONSE)
                    ),
                )
                return
            }
            val updated = current.grants.map { grant ->
                if (grant.grantId == grantId) {
                    grant.copy(status = "revoked", revokedAt = revocation.revokedAt)
                } else {
                    grant
                }
            }
            val active = updated.filter { it.active }
            _state.value = current.copy(
                grants = updated,
                busy = false,
                focus = normalizeGrantsFocus(current.focus, active.size),
                message = PairingMessage.success(
                    "ההרשאה בוטלה. הגישה מהטלפון הופסקה בחדר ${current.paired.roomName}."
                ),
            )
        }.onFailure { error ->
            _state.value = current.copy(
                busy = false,
                message = PairingMessage.error(
                    PairingErrorText.fromThrowable(
                        error,
                        "ביטול ההרשאה לא הושלם. ההרשאה עשויה להיות פעילה.",
                    )
                ),
            )
        }
    }

    private suspend fun runUnpair() {
        val result = try {
            withContext(ioDispatcher) { gateways.repository.unpair() }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        if (disposed) return
        result.onSuccess {
            pairedInfo = null
            onPairedStatusChanged(false, null)
            _state.value = PairingUiState.Overview(
                paired = null,
                loading = false,
                focusAction = 0,
                message = PairingMessage.success(
                    "הצימוד המקומי נותק. מסך הבית נשמר ללא שינוי."
                ),
            )
        }.onFailure { error ->
            val current = _state.value
            if (current is PairingUiState.Grants) {
                _state.value = current.copy(
                    busy = false,
                    message = PairingMessage.error(
                        PairingErrorText.fromThrowable(
                            error,
                            "לא ניתן להשלים את הניתוק המקומי. מסך הבית לא השתנה.",
                        )
                    ),
                )
            }
        }
    }

    private fun overviewState(): PairingUiState.Overview =
        PairingUiState.Overview(
            paired = pairedInfo,
            loading = false,
            focusAction = 0,
            message = null,
        )

    private fun normalizeGrantsFocus(focus: GrantsFocus, activeCount: Int): GrantsFocus =
        when (focus.area) {
            GrantsArea.Grants -> if (activeCount <= 0) {
                GrantsFocus(GrantsArea.Actions, 0)
            } else {
                focus.copy(index = focus.index.coerceIn(0, activeCount - 1))
            }
            GrantsArea.Actions -> focus.copy(
                index = focus.index.coerceIn(0, GRANT_ACTIONS.lastIndex)
            )
        }

    private fun beginOperation(): Long {
        operationCounter++
        activeOperation = operationCounter
        return activeOperation
    }

    private fun cancelOperation() {
        operationCounter++
        activeOperation = operationCounter
    }
}
