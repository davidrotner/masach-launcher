package io.github.davidrotner.masach.ui.updates

import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.moveGridIndex

internal data class UpdatesLocalState(
    val focusArea: UpdatesFocusArea = UpdatesFocusArea.ACTIONS,
    val focusedActionId: UpdatesActionId = UpdatesActionId.CHECK_NOW,
    val focusedMode: UpdatesMode? = null,
    val installConfirmVisible: Boolean = false,
    val installConfirmFocus: UpdatesDialogFocus = UpdatesDialogFocus.CANCEL,
    val message: UpdatesMessage? = null,
    val notesReturnArea: UpdatesFocusArea = UpdatesFocusArea.ACTIONS,
)

internal data class UpdatesKeyOutcome(
    val local: UpdatesLocalState,
    val command: UpdatesPortCommand? = null,
    val effect: UpdatesHostEffect? = null,
    val notesScrollSteps: Int = 0,
)

private fun UpdatesKey.toDirection(): NavDirection = when (this) {
    UpdatesKey.Left -> NavDirection.Left
    UpdatesKey.Right -> NavDirection.Right
    UpdatesKey.Up -> NavDirection.Up
    UpdatesKey.Down -> NavDirection.Down
    UpdatesKey.Ok,
    UpdatesKey.Back,
    -> throw IllegalArgumentException("Not a direction")
}

private fun actionIndexFor(
    actions: List<UpdatesAction>,
    focusedActionId: UpdatesActionId?,
): Int {
    if (actions.isEmpty()) return 0
    val index = actions.indexOfFirst { it.id == focusedActionId }
    return if (index >= 0) index else 0
}

private fun modeIndexFor(mode: UpdatesMode): Int = mode.ordinal

internal fun reduceUpdatesKey(
    snapshot: UpdatesSnapshot,
    local: UpdatesLocalState,
    key: UpdatesKey,
): UpdatesKeyOutcome {
    val initialUi = buildUpdatesUi(snapshot, local)
    val modal = initialUi.modal
    if (modal != null) {
        return reduceModalKey(snapshot, local, key, modal)
    }
    // A confirmation dialog that is no longer valid (for example trust lost or
    // download removed) is closed before processing the key.
    val activeLocal = if (local.installConfirmVisible) {
        local.copy(installConfirmVisible = false)
    } else {
        local
    }
    val ui = if (activeLocal === local) initialUi else buildUpdatesUi(snapshot, activeLocal)

    return when (key) {
        UpdatesKey.Back -> UpdatesKeyOutcome(
            local = activeLocal,
            effect = UpdatesHostEffect.Close,
        )
        UpdatesKey.Up -> when (ui.focusArea) {
            UpdatesFocusArea.ACTIONS -> UpdatesKeyOutcome(
                local = activeLocal.copy(
                    focusArea = UpdatesFocusArea.MODES,
                    focusedMode = activeLocal.focusedMode ?: snapshot.mode,
                )
            )
            UpdatesFocusArea.MODES -> if (ui.notesText != null) {
                UpdatesKeyOutcome(
                    local = activeLocal.copy(focusArea = UpdatesFocusArea.NOTES)
                )
            } else {
                UpdatesKeyOutcome(
                    local = activeLocal.copy(focusArea = UpdatesFocusArea.ACTIONS)
                )
            }
            UpdatesFocusArea.NOTES -> UpdatesKeyOutcome(
                local = activeLocal,
                notesScrollSteps = -1,
            )
        }
        UpdatesKey.Down -> when (ui.focusArea) {
            UpdatesFocusArea.ACTIONS -> UpdatesKeyOutcome(
                local = activeLocal.copy(
                    focusArea = UpdatesFocusArea.MODES,
                    focusedMode = activeLocal.focusedMode ?: snapshot.mode,
                )
            )
            UpdatesFocusArea.MODES -> UpdatesKeyOutcome(
                local = activeLocal.copy(focusArea = UpdatesFocusArea.ACTIONS)
            )
            UpdatesFocusArea.NOTES -> UpdatesKeyOutcome(
                local = activeLocal,
                notesScrollSteps = 1,
            )
        }
        UpdatesKey.Left,
        UpdatesKey.Right,
        -> when (ui.focusArea) {
            UpdatesFocusArea.ACTIONS -> {
                if (ui.actions.isEmpty()) return UpdatesKeyOutcome(activeLocal)
                val currentIndex = actionIndexFor(ui.actions, ui.focusedActionId)
                val nextIndex = moveGridIndex(
                    index = currentIndex,
                    count = ui.actions.size,
                    columns = ui.actions.size,
                    direction = key.toDirection(),
                    rtl = true,
                )
                UpdatesKeyOutcome(
                    local = activeLocal.copy(
                        focusedActionId = ui.actions[nextIndex].id,
                    )
                )
            }
            UpdatesFocusArea.MODES -> {
                val modes = ui.modes
                if (modes.isEmpty()) return UpdatesKeyOutcome(activeLocal)
                val currentIndex = modeIndexFor(ui.focusedMode).coerceIn(0, modes.lastIndex)
                val nextIndex = moveGridIndex(
                    index = currentIndex,
                    count = modes.size,
                    columns = modes.size,
                    direction = key.toDirection(),
                    rtl = true,
                )
                UpdatesKeyOutcome(
                    local = activeLocal.copy(
                        focusedMode = modes[nextIndex].mode,
                    )
                )
            }
            UpdatesFocusArea.NOTES -> UpdatesKeyOutcome(
                local = activeLocal.copy(focusArea = UpdatesFocusArea.MODES)
            )
        }
        UpdatesKey.Ok -> when (ui.focusArea) {
            UpdatesFocusArea.NOTES -> UpdatesKeyOutcome(local = activeLocal)
            UpdatesFocusArea.ACTIONS -> {
                val action = ui.actions.firstOrNull { it.id == ui.focusedActionId }
                    ?: return UpdatesKeyOutcome(
                        local = activeLocal.copy(
                            message = UpdatesMessage.error("אין פעולה זמינה כרגע."),
                        )
                    )
                if (!action.enabled) {
                    return UpdatesKeyOutcome(
                        local = activeLocal.copy(
                            message = UpdatesMessage.error(
                                action.disabledReason ?: "הפעולה אינה זמינה כרגע.",
                            ),
                        )
                    )
                }
                when (action.id) {
                    UpdatesActionId.CHECK_NOW -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        command = UpdatesPortCommand.CheckNow,
                    )
                    UpdatesActionId.DOWNLOAD -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        command = UpdatesPortCommand.DownloadUpdate,
                    )
                    UpdatesActionId.INSTALL_NOW -> UpdatesKeyOutcome(
                        local = activeLocal.copy(
                            installConfirmVisible = true,
                            installConfirmFocus = UpdatesDialogFocus.CANCEL,
                            message = null,
                        )
                    )
                    UpdatesActionId.CANCEL -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        command = UpdatesPortCommand.CancelActiveOperation,
                    )
                    UpdatesActionId.RETRY -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        command = UpdatesPortCommand.RetryLastOperation,
                    )
                    UpdatesActionId.DELETE -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        command = UpdatesPortCommand.DeleteDownload,
                    )
                    UpdatesActionId.DEFER -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        command = UpdatesPortCommand.DeferUpdate,
                    )
                    UpdatesActionId.OPEN_INSTALL_PERMISSION -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        effect = UpdatesHostEffect.OpenInstallPermissionSettings,
                    )
                    UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION -> UpdatesKeyOutcome(
                        local = activeLocal.copy(message = null),
                        effect = UpdatesHostEffect.RequestNotificationPermission,
                    )
                }
            }
            UpdatesFocusArea.MODES -> UpdatesKeyOutcome(
                local = activeLocal.copy(message = null),
                command = UpdatesPortCommand.SetMode(ui.focusedMode),
            )
        }
    }
}

private fun reduceModalKey(
    snapshot: UpdatesSnapshot,
    local: UpdatesLocalState,
    key: UpdatesKey,
    modal: UpdatesInstallConfirmation,
): UpdatesKeyOutcome = when (key) {
    UpdatesKey.Back -> UpdatesKeyOutcome(
        local = local.copy(installConfirmVisible = false),
    )
    UpdatesKey.Up,
    UpdatesKey.Down,
    -> UpdatesKeyOutcome(local = local)
    UpdatesKey.Left,
    UpdatesKey.Right,
    -> {
        val currentIndex = if (modal.focused == UpdatesDialogFocus.CONFIRM) 0 else 1
        val nextIndex = moveGridIndex(
            index = currentIndex,
            count = 2,
            columns = 2,
            direction = key.toDirection(),
            rtl = true,
        )
        UpdatesKeyOutcome(
            local = local.copy(
                installConfirmFocus = if (nextIndex == 0) {
                    UpdatesDialogFocus.CONFIRM
                } else {
                    UpdatesDialogFocus.CANCEL
                },
            )
        )
    }
    UpdatesKey.Ok -> when (modal.focused) {
        UpdatesDialogFocus.CONFIRM -> {
            // Explicit local key confirmation: this is the only place the UI
            // emits a local-install approval command, and only while the
            // dialog is visible for a fully verified completed download.
            if (snapshot.trustAnchorConfigured &&
                snapshot.permissions.installPackagesGranted &&
                snapshot.downloadState is UpdatesDownloadState.Completed
            ) {
                UpdatesKeyOutcome(
                    local = local.copy(installConfirmVisible = false),
                    command = UpdatesPortCommand.ApproveLocalInstall,
                )
            } else {
                UpdatesKeyOutcome(
                    local = local.copy(
                        installConfirmVisible = false,
                        message = UpdatesMessage.error(
                            "לא ניתן לאשר התקנה: העדכון או ההרשאה אינם זמינים עוד.",
                        ),
                    )
                )
            }
        }
        UpdatesDialogFocus.CANCEL -> UpdatesKeyOutcome(
            local = local.copy(installConfirmVisible = false),
        )
    }
}

internal fun updatesMessageForOutcome(
    command: UpdatesPortCommand,
    outcome: UpdatesCommandOutcome,
): UpdatesMessage? = when (outcome) {
    UpdatesCommandOutcome.Accepted -> when (command) {
        UpdatesPortCommand.CheckNow -> null
        UpdatesPortCommand.DownloadUpdate -> UpdatesMessage.info("ההורדה החלה.")
        UpdatesPortCommand.CancelActiveOperation -> UpdatesMessage.info("הביטול התקבל.")
        UpdatesPortCommand.DeleteDownload -> UpdatesMessage.info("ההורדה נמחקה.")
        UpdatesPortCommand.DeferUpdate -> UpdatesMessage.info("העדכון נדחה.")
        UpdatesPortCommand.RetryLastOperation -> UpdatesMessage.info("הניסיון החוזר החל.")
        is UpdatesPortCommand.SetMode -> UpdatesMessage.info("המצב נשמר.")
        UpdatesPortCommand.ApproveLocalInstall ->
            UpdatesMessage.info("הבקשה הועברה לאישור מערכת Android. האישור ניתן בשלט בלבד.")
    }
    UpdatesCommandOutcome.Deduplicated ->
        UpdatesMessage.info("הפעולה כבר פעילה.")
    is UpdatesCommandOutcome.Rejected -> UpdatesMessage.error(
        updatesRejectionMessage(outcome.rejection),
    )
}

internal fun applyUpdatesCommandOutcome(
    local: UpdatesLocalState,
    command: UpdatesPortCommand,
    outcome: UpdatesCommandOutcome,
): UpdatesLocalState = local.copy(
    installConfirmVisible = if (command == UpdatesPortCommand.ApproveLocalInstall) {
        false
    } else {
        local.installConfirmVisible
    },
    message = updatesMessageForOutcome(command, outcome),
)

/**
 * Vertical list navigation (owner-approved layout, 2026-12-17): actions then
 * modes in one column. Returns null when the key is not handled here, so the
 * reducer keeps its own behaviour (notes scrolling, modal, OK, Back).
 */
internal fun updatesListNav(ui: UpdatesUi, local: UpdatesLocalState, key: UpdatesKey): UpdatesLocalState? {
    if (ui.modal != null) return null
    if (ui.focusArea == UpdatesFocusArea.NOTES) {
        return when (key) {
            UpdatesKey.Right -> local.copy(
                focusArea = local.notesReturnArea,
                notesReturnArea = UpdatesFocusArea.ACTIONS,
            )
            UpdatesKey.Left -> local // Already in the left pane.
            else -> null // Leave scrolling and Back to the regular reducer.
        }
    }
    if (key == UpdatesKey.Left) {
        return if (ui.notesText != null) {
            local.copy(focusArea = UpdatesFocusArea.NOTES, notesReturnArea = ui.focusArea)
        } else {
            local
        }
    }
    if (key == UpdatesKey.Right) return local
    if (key != UpdatesKey.Up && key != UpdatesKey.Down) return null
    val actions = ui.actions
    val modes = ui.modes
    val total = actions.size + modes.size
    if (total == 0) return local
    val current = when (ui.focusArea) {
        UpdatesFocusArea.ACTIONS ->
            actions.indexOfFirst { it.id == ui.focusedActionId }.coerceAtLeast(0)
        else -> actions.size + modes.indexOfFirst { it.mode == ui.focusedMode }.coerceAtLeast(0)
    }
    val next = (current + if (key == UpdatesKey.Down) 1 else -1).coerceIn(0, total - 1)
    return if (next < actions.size) {
        local.copy(focusArea = UpdatesFocusArea.ACTIONS, focusedActionId = actions[next].id)
    } else {
        local.copy(focusArea = UpdatesFocusArea.MODES, focusedMode = modes[next - actions.size].mode)
    }
}
