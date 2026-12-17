package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.backup.profile.ProfileBackupAdapter
import io.github.davidrotner.masach.backup.profile.ProfileExportError
import io.github.davidrotner.masach.backup.profile.ProfileExportResult
import io.github.davidrotner.masach.backup.profile.ProfileImportApplyResult
import io.github.davidrotner.masach.backup.profile.PersonalWallpaperBackupConfig
import io.github.davidrotner.masach.backup.profile.ProfilePreviewError
import io.github.davidrotner.masach.backup.profile.ProfilePreviewResult
import io.github.davidrotner.masach.backup.storage.BackupCancellation
import io.github.davidrotner.masach.backup.storage.BackupExportResult
import io.github.davidrotner.masach.backup.storage.BackupPickerOutcome
import io.github.davidrotner.masach.backup.storage.BackupPickerLaunchResult
import io.github.davidrotner.masach.backup.storage.BackupRestoreResult
import io.github.davidrotner.masach.backup.storage.BackupStorage
import io.github.davidrotner.masach.backup.storage.BackupStorageFailure
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelectionCommitter
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalInputSource
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalOwnerConfirmation
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPreview
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.moveGridFocus
import io.github.davidrotner.masach.ui.moveGridIndex
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Narrow file seam around the storage layer. The production implementation
 * delegates directly to [BackupStorage]; tests can inject synthetic outcomes
 * or wire a real [BackupStorage.forTesting] instance.
 */
internal interface BackupFileGateway {
    suspend fun exportToNewDocument(
        contentUri: String,
        document: BackupDocument,
        password: CharArray,
        cancellation: BackupCancellation,
    ): BackupExportResult

    suspend fun readForPreview(
        contentUri: String,
        password: CharArray,
        cancellation: BackupCancellation,
    ): BackupRestoreResult
}

internal class StorageBackupFileGateway(
    private val storage: BackupStorage,
) : BackupFileGateway {
    override suspend fun exportToNewDocument(
        contentUri: String,
        document: BackupDocument,
        password: CharArray,
        cancellation: BackupCancellation,
    ): BackupExportResult = storage.exportToNewDocument(
        contentUri = contentUri,
        document = document,
        password = password,
        cancellation = cancellation,
    )

    override suspend fun readForPreview(
        contentUri: String,
        password: CharArray,
        cancellation: BackupCancellation,
    ): BackupRestoreResult = storage.readForPreview(
        contentUri = contentUri,
        password = password,
        cancellation = cancellation,
    )
}

/**
 * Self-contained UI state machine for local encrypted backup/restore.
 *
 * Passwords only live in [SecretChars] edit buffers or in the transient
 * [BackupCommand] snapshot consumed by [run], which zeroes it in finally.
 * The selected SAF URI is kept in a private field, never in UI state.
 */
internal class BackupFlowController(
    private val settings: Settings,
    private val storage: BackupFileGateway,
    /**
     * Returns installed package IDs, `emptySet()` for a known empty catalog,
     * or `null` when the catalog is unavailable (for example still loading or
     * a provider failure). Throwing is also treated as unavailable.
     */
    private val installedPackages: () -> Set<String>?,
    private val sourceVersionName: String,
    private val sourceVersionCode: Int,
    private val now: () -> Instant = { Instant.now() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onRestored: (ProfileSnapshot) -> Unit = {},
    private val onClose: () -> Unit = {},
    private val personalWallpaperConfig: PersonalWallpaperBackupConfig? = null,
    private val localConfirmationId: () -> String = {
        "backup-" + java.util.UUID.randomUUID().toString()
    },
) {
    private val _state = MutableStateFlow<BackupUiState>(BackupUiState.Menu())
    val state: StateFlow<BackupUiState> = _state

    private val password = SecretChars()
    private val confirmation = SecretChars()
    private var selectedUri: String? = null
    private val cancelRequested = AtomicBoolean(false)
    private var disposed = false
    private var includePersonalWallpaperRequested = false

    fun onKey(key: BackupKey): BackupCommand? {
        if (disposed) return null
        return when (val current = _state.value) {
            is BackupUiState.Menu -> handleMenuKey(current, key)
            is BackupUiState.AwaitingPicker -> {
                if (key == BackupKey.Back) {
                    selectedUri = null
                    clearSecrets()
                    val text = when (current.purpose) {
                        BackupPurpose.Export -> "הבחירה בוטלה. לא נוצר קובץ."
                        BackupPurpose.Import -> "הבחירה בוטלה. לא בוצע שינוי."
                    }
                    _state.value = menuFor(current.purpose, BackupMessage.info(text))
                }
                null
            }
            is BackupUiState.PasswordEntry -> handlePasswordKey(current, key)
            is BackupUiState.Busy -> {
                if (key == BackupKey.Back && !current.cancelling) {
                    cancelRequested.set(true)
                    _state.value = current.copy(cancelling = true)
                }
                null
            }
            is BackupUiState.Preview -> handlePreviewKey(current, key)
            BackupUiState.Applying -> null
            is BackupUiState.Restored,
            is BackupUiState.Exported -> {
                if (key == BackupKey.Ok || key == BackupKey.Back) onClose()
                null
            }
        }
    }

    fun onPickerLaunchResult(
        purpose: BackupPurpose,
        result: BackupPickerLaunchResult,
    ) {
        val current = _state.value
        if (current !is BackupUiState.AwaitingPicker || current.purpose != purpose) return
        if (result == BackupPickerLaunchResult.Launched) return
        val text = when (result) {
            BackupPickerLaunchResult.MissingPicker -> when (purpose) {
                BackupPurpose.Export ->
                    "לא נמצא בורר קבצים לשמירת גיבוי במכשיר. לא נוצר קובץ."
                BackupPurpose.Import ->
                    "לא נמצא בורר קבצים לפתיחת גיבוי במכשיר. לא בוצע שינוי."
            }
            BackupPickerLaunchResult.Unavailable -> when (purpose) {
                BackupPurpose.Export ->
                    "בורר הקבצים אינו זמין לשמירת גיבוי במכשיר (למשל חסימה במדיניות). לא נוצר קובץ."
                BackupPurpose.Import ->
                    "בורר הקבצים אינו זמין לפתיחת גיבוי במכשיר (למשל חסימה במדיניות). לא בוצע שינוי."
            }
            BackupPickerLaunchResult.Launched -> return
        }
        selectedUri = null
        clearSecrets()
        _state.value = menuFor(purpose, BackupMessage.error(text))
    }

    fun onPickerResult(
        purpose: BackupPurpose,
        outcome: BackupPickerOutcome,
    ) {
        val current = _state.value
        if (current !is BackupUiState.AwaitingPicker || current.purpose != purpose) return
        clearSecrets()
        when (outcome) {
            is BackupPickerOutcome.Selected -> {
                selectedUri = outcome.uri
                _state.value = BackupUiState.PasswordEntry(
                    purpose = purpose,
                    includePersonalWallpaper =
                        purpose == BackupPurpose.Export && includePersonalWallpaperRequested,
                )
            }
            BackupPickerOutcome.Cancelled -> {
                selectedUri = null
                val text = when (purpose) {
                    BackupPurpose.Export -> "הבחירה בוטלה. לא נוצר קובץ."
                    BackupPurpose.Import -> "הבחירה בוטלה. לא בוצע שינוי."
                }
                _state.value = menuFor(purpose, BackupMessage.info(text))
            }
            is BackupPickerOutcome.Failed -> {
                selectedUri = null
                val text = when (purpose) {
                    BackupPurpose.Export ->
                        "לא נבחר יעד תקין לשמירת הגיבוי. לא נוצר קובץ."
                    BackupPurpose.Import ->
                        "לא נבחר קובץ גיבוי תקין. לא בוצע שינוי."
                }
                _state.value = menuFor(purpose, BackupMessage.error(text))
            }
        }
    }

    /**
     * Executes an async command from [onKey]. The command's password snapshot
     * is wiped in finally on every path, including cancellation and errors.
     */
    suspend fun run(command: BackupCommand) {
        when (command) {
            is BackupCommand.OpenPicker -> Unit
            is BackupCommand.Export -> runExport(command.password, command.includePersonalWallpaper)
            is BackupCommand.PreviewImport -> runPreview(command.password)
            is BackupCommand.Apply -> runApply(command.preview)
        }
    }

    /**
     * Irreversible best-effort cleanup when the composable leaves composition:
     * flag cooperative cancellation, clear edit buffers and drop the URI.
     */
    fun dispose() {
        disposed = true
        cancelRequested.set(true)
        cancelPersonalPreview((_state.value as? BackupUiState.Preview)?.preview?.personalWallpaperPreview)
        clearSecrets()
        selectedUri = null
    }

    private fun handleMenuKey(current: BackupUiState.Menu, key: BackupKey): BackupCommand? =
        when (key) {
            BackupKey.Left, BackupKey.Right -> {
                val direction = if (key == BackupKey.Left) NavDirection.Left else NavDirection.Right
                _state.value = current.copy(
                    selectedAction = moveGridIndex(
                        index = current.selectedAction,
                        count = 2,
                        columns = 2,
                        direction = direction,
                        rtl = true,
                    )
                )
                null
            }
            BackupKey.Up, BackupKey.Down -> {
                includePersonalWallpaperRequested = !current.includePersonalWallpaper
                _state.value = current.copy(
                    includePersonalWallpaper = includePersonalWallpaperRequested,
                    message = null,
                )
                null
            }
            BackupKey.Ok -> {
                val purpose = if (current.selectedAction == 0) {
                    BackupPurpose.Export
                } else {
                    BackupPurpose.Import
                }
                clearSecrets()
                selectedUri = null
                includePersonalWallpaperRequested =
                    purpose == BackupPurpose.Export && current.includePersonalWallpaper
                _state.value = BackupUiState.AwaitingPicker(purpose)
                BackupCommand.OpenPicker(purpose)
            }
            BackupKey.Back -> {
                onClose()
                null
            }
        }

    private fun handlePasswordKey(
        current: BackupUiState.PasswordEntry,
        key: BackupKey,
    ): BackupCommand? {
        return when (key) {
            BackupKey.Back -> {
                cancelPassword(current.purpose)
                null
            }
            BackupKey.Ok -> activatePasswordFocus(current)
            BackupKey.Up, BackupKey.Down, BackupKey.Left, BackupKey.Right ->
                movePasswordFocus(current, key)
        }
    }

    private fun movePasswordFocus(
        current: BackupUiState.PasswordEntry,
        key: BackupKey,
    ): BackupCommand? {
        val fieldCount = if (current.purpose == BackupPurpose.Export) 2 else 1
        val focus = current.focus
        when (focus) {
            is PasswordFocus.Field -> {
                when (key) {
                    BackupKey.Left -> {
                        val next = (focus.index + 1).coerceAtMost(fieldCount - 1)
                        _state.value = current.copy(
                            focus = PasswordFocus.Field(next),
                            activeField = next,
                        )
                    }
                    BackupKey.Right -> {
                        val next = (focus.index - 1).coerceAtLeast(0)
                        _state.value = current.copy(
                            focus = PasswordFocus.Field(next),
                            activeField = next,
                        )
                    }
                    BackupKey.Down -> {
                        _state.value = current.copy(focus = PasswordFocus.Key(0, 0))
                    }
                    else -> Unit
                }
            }
            is PasswordFocus.Key -> {
                val rowSizes = passwordGridRowSizes(current.page, current.upper, current.purpose)
                val gridFocus = GridFocus(row = focus.row, col = focus.col)
                when (key) {
                    BackupKey.Up -> {
                        if (focus.row == 0) {
                            _state.value = current.copy(
                                focus = PasswordFocus.Field(current.activeField)
                            )
                        } else {
                            val next = moveGridFocus(
                                focus = gridFocus,
                                rowSizes = rowSizes,
                                direction = NavDirection.Up,
                                rtl = false,
                            )
                            _state.value = current.copy(
                                focus = PasswordFocus.Key(next.row, next.col)
                            )
                        }
                    }
                    BackupKey.Down, BackupKey.Left, BackupKey.Right -> {
                        val direction = when (key) {
                            BackupKey.Down -> NavDirection.Down
                            BackupKey.Left -> NavDirection.Left
                            else -> NavDirection.Right
                        }
                        val next = moveGridFocus(
                            focus = gridFocus,
                            rowSizes = rowSizes,
                            direction = direction,
                            rtl = false,
                        )
                        _state.value = current.copy(
                            focus = PasswordFocus.Key(next.row, next.col)
                        )
                    }
                    else -> Unit
                }
            }
        }
        return null
    }

    private fun activatePasswordFocus(current: BackupUiState.PasswordEntry): BackupCommand? {
        val focus = current.focus
        if (focus is PasswordFocus.Field) return null
        val gridFocus = focus as PasswordFocus.Key
        val keyRows = passwordKeyRows(current.page, current.upper)
        val actions = passwordActions(current.purpose)
        if (gridFocus.row < keyRows.size) {
            val label = keyRows[gridFocus.row].getOrNull(gridFocus.col) ?: return null
            if (label.length != 1) return null
            return appendPasswordChar(current, label[0])
        }
        val action = actions.getOrNull(gridFocus.col) ?: return null
        if (gridFocus.row != keyRows.size) return null
        return performPasswordAction(current, action)
    }

    private fun appendPasswordChar(
        current: BackupUiState.PasswordEntry,
        ch: Char,
    ): BackupCommand? {
        val target = activeSecret(current)
        if (target.append(ch)) {
            _state.value = current.copy(
                passwordLength = password.length,
                confirmationLength = confirmation.length,
                message = null,
            )
        } else {
            _state.value = current.copy(
                message = BackupMessage.error("הסיסמה ארוכה מדי (עד 1024 בתים ב־UTF-8)."),
            )
        }
        return null
    }

    private fun performPasswordAction(
        current: BackupUiState.PasswordEntry,
        action: PasswordAction,
    ): BackupCommand? = when (action) {
        PasswordAction.Backspace -> {
            activeSecret(current).backspace()
            _state.value = current.copy(
                passwordLength = password.length,
                confirmationLength = confirmation.length,
                message = null,
            )
            null
        }
        PasswordAction.Clear -> {
            activeSecret(current).clear()
            _state.value = current.copy(
                passwordLength = password.length,
                confirmationLength = confirmation.length,
                message = null,
            )
            null
        }
        PasswordAction.SwitchField -> {
            if (current.purpose == BackupPurpose.Export) {
                val next = if (current.activeField == 0) 1 else 0
                _state.value = current.copy(
                    activeField = next,
                    focus = PasswordFocus.Field(next),
                    message = null,
                )
            }
            null
        }
        PasswordAction.Shift -> {
            _state.value = current.copy(upper = !current.upper, message = null)
            null
        }
        PasswordAction.Page -> {
            val nextPage = current.page.next()
            val oldKeyRowCount = passwordKeyRows(current.page, current.upper).size
            val newKeyRows = passwordKeyRows(nextPage, current.upper)
            val nextFocus = when (val focus = current.focus) {
                is PasswordFocus.Field -> focus
                is PasswordFocus.Key -> {
                    if (focus.row >= oldKeyRowCount) {
                        val actionsSize = passwordActions(current.purpose).size
                        PasswordFocus.Key(
                            row = newKeyRows.size,
                            col = focus.col.coerceIn(0, actionsSize - 1),
                        )
                    } else {
                        val row = focus.row.coerceIn(0, newKeyRows.lastIndex)
                        PasswordFocus.Key(
                            row = row,
                            col = focus.col.coerceIn(0, newKeyRows[row].lastIndex),
                        )
                    }
                }
            }
            _state.value = current.copy(
                page = nextPage,
                focus = nextFocus,
                message = null,
            )
            null
        }
        PasswordAction.Submit -> submitPassword(current)
        PasswordAction.Cancel -> {
            cancelPassword(current.purpose)
            null
        }
    }

    private fun activeSecret(current: BackupUiState.PasswordEntry): SecretChars =
        if (current.purpose == BackupPurpose.Export && current.activeField == 1) {
            confirmation
        } else {
            password
        }

    private fun submitPassword(current: BackupUiState.PasswordEntry): BackupCommand? {
        if (password.length == 0) {
            _state.value = current.copy(
                message = BackupMessage.error("יש להזין סיסמה."),
                activeField = 0,
                focus = PasswordFocus.Field(0),
            )
            return null
        }
        if (password.utf8Bytes > SecretChars.MAX_UTF8_BYTES) {
            _state.value = current.copy(
                message = BackupMessage.error("הסיסמה ארוכה מדי (עד 1024 בתים ב־UTF-8)."),
            )
            return null
        }
        if (selectedUri == null) {
            clearSecrets()
            _state.value = menuFor(
                current.purpose,
                BackupMessage.error("לא נבחר קובץ גיבוי. יש לבחור קובץ מחדש."),
            )
            return null
        }
        if (current.purpose == BackupPurpose.Export) {
            if (confirmation.length == 0 || !password.matches(confirmation)) {
                confirmation.clear()
                _state.value = current.copy(
                    confirmationLength = 0,
                    activeField = 1,
                    focus = PasswordFocus.Field(1),
                    message = BackupMessage.error(
                        "הסיסמאות אינן תואמות. יש להזין שוב את שדה האימות."
                    ),
                )
                return null
            }
            val snapshot = password.copyChars()
            val includeWallpaper = current.includePersonalWallpaper
            clearSecrets()
            _state.value = BackupUiState.Busy(BackupBusyKind.Export)
            return BackupCommand.Export(snapshot, includeWallpaper)
        }
        val snapshot = password.copyChars()
        clearSecrets()
        _state.value = BackupUiState.Busy(BackupBusyKind.PreviewImport)
        return BackupCommand.PreviewImport(snapshot)
    }

    private fun cancelPassword(purpose: BackupPurpose) {
        clearSecrets()
        selectedUri = null
        val text = when (purpose) {
            BackupPurpose.Export -> "הייצוא בוטל. לא נוצר קובץ."
            BackupPurpose.Import -> "השחזור בוטל. הפרופיל המקומי לא השתנה."
        }
        _state.value = menuFor(purpose, BackupMessage.info(text))
    }

    private fun handlePreviewKey(
        current: BackupUiState.Preview,
        key: BackupKey,
    ): BackupCommand? = when (key) {
        BackupKey.Left, BackupKey.Right -> {
            val direction = if (key == BackupKey.Left) NavDirection.Left else NavDirection.Right
            _state.value = current.copy(
                decisionIndex = moveGridIndex(
                    index = current.decisionIndex,
                    count = 2,
                    columns = 2,
                    direction = direction,
                    rtl = true,
                )
            )
            null
        }
        BackupKey.Ok -> {
            if (current.decisionIndex == 0) {
                _state.value = BackupUiState.Applying
                BackupCommand.Apply(current.preview)
            } else {
                cancelPreview()
                null
            }
        }
        BackupKey.Back -> {
            cancelPreview()
            null
        }
        BackupKey.Up, BackupKey.Down -> null
    }

    private fun cancelPreview() {
        val current = _state.value
        if (current is BackupUiState.Preview) {
            cancelPersonalPreview(current.preview.personalWallpaperPreview)
        }
        selectedUri = null
        clearSecrets()
        _state.value = menuFor(
            BackupPurpose.Import,
            BackupMessage.info("השחזור בוטל. הפרופיל המקומי לא השתנה."),
        )
    }

    private fun cancelPersonalPreview(preview: WallpaperPreview?) {
        val config = personalWallpaperConfig ?: return
        if (preview == null) return
        runCatching { config.controller.cancelPreview(preview, config.owner) }
    }

    private fun menuFor(
        purpose: BackupPurpose,
        message: BackupMessage? = null,
    ): BackupUiState.Menu {
        includePersonalWallpaperRequested = false
        return BackupUiState.Menu(
            selectedAction = if (purpose == BackupPurpose.Import) 1 else 0,
            message = message,
            includePersonalWallpaper = false,
        )
    }

    private suspend fun runExport(
        passwordSnapshot: CharArray,
        includePersonalWallpaper: Boolean,
    ) {
        val uri = selectedUri
        if (uri == null) {
            passwordSnapshot.fill('\u0000')
            _state.value = menuFor(
                BackupPurpose.Export,
                BackupMessage.error("לא נבחר יעד שמירה. לא נוצר קובץ."),
            )
            return
        }
        cancelRequested.set(false)
        var cancelled = false
        val outcome = try {
            withContext(ioDispatcher) {
                when (val exported = ProfileBackupAdapter.exportDocument(
                    settings = settings,
                    sourceVersionName = sourceVersionName,
                    sourceVersionCode = sourceVersionCode,
                    // BackupFormat stores whole seconds; normalize here so a
                    // real Instant.now() clock with fractional nanos works.
                    exportedAt = now().truncatedTo(ChronoUnit.SECONDS),
                    includePersonalWallpaper = includePersonalWallpaper,
                    personalWallpaperSource =
                        if (includePersonalWallpaper) personalWallpaperConfig?.exportSource() else null,
                )) {
                    is ProfileExportResult.Rejected -> ExportOutcome.DocumentError(exported.error)
                    is ProfileExportResult.Success -> {
                        val document = exported.value
                        val result = try {
                            storage.exportToNewDocument(
                                contentUri = uri,
                                document = document,
                                password = passwordSnapshot,
                                cancellation = BackupCancellation { cancelRequested.get() },
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            BackupExportResult.Failed(
                                failure = BackupStorageFailure.EXPORT_WRITE_FAILED,
                                partialWrite = true,
                            )
                        } finally {
                            document.profile.personalWallpaper?.fill(0)
                        }
                        ExportOutcome.Storage(result)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            cancelled = cancelRequested.getAndSet(false)
            passwordSnapshot.fill('\u0000')
        }
        selectedUri = null
        clearSecrets()
        when (outcome) {
            is ExportOutcome.DocumentError -> {
                _state.value = menuFor(
                    BackupPurpose.Export,
                    BackupMessage.error(
                        BackupFailureText.profileExportErrorMessage(outcome.error)
                    ),
                )
            }
            is ExportOutcome.Storage -> when (val result = outcome.result) {
                is BackupExportResult.Exported -> {
                    _state.value = BackupUiState.Exported(result.bytesWritten)
                }
                is BackupExportResult.Failed -> {
                    val failure = result.failure
                    if (failure == BackupStorageFailure.CANCELLED ||
                        (cancelled && failure != BackupStorageFailure.EXPORT_WRITE_FAILED)
                    ) {
                        val text = if (result.partialWrite) {
                            "הייצוא בוטל. ייתכן שנוצר קובץ ריק, או קובץ חלק או לא מאומת " +
                                "ביעד; אין להשתמש בו כגיבוי."
                        } else {
                            "הייצוא בוטל. לא נוצר קובץ."
                        }
                        _state.value = menuFor(
                            BackupPurpose.Export,
                            BackupMessage(
                                kind = if (result.partialWrite) {
                                    BackupMessageKind.Error
                                } else {
                                    BackupMessageKind.Info
                                },
                                text = text,
                            ),
                        )
                    } else {
                        _state.value = menuFor(
                            BackupPurpose.Export,
                            BackupMessage.error(
                                BackupFailureText.exportFailureMessage(
                                    failure = failure,
                                    partialWrite = result.partialWrite,
                                    bytesWritten = result.bytesWritten,
                                )
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun runPreview(passwordSnapshot: CharArray) {
        val uri = selectedUri
        if (uri == null) {
            passwordSnapshot.fill('\u0000')
            _state.value = menuFor(
                BackupPurpose.Import,
                BackupMessage.error("לא נבחר קובץ גיבוי. יש לבחור קובץ מחדש."),
            )
            return
        }
        cancelRequested.set(false)
        var cancelled = false
        val outcome = try {
            withContext(ioDispatcher) {
                val installed = try {
                    installedPackages()
                } catch (_: Exception) {
                    null
                }
                val read = try {
                    storage.readForPreview(
                        contentUri = uri,
                        password = passwordSnapshot,
                        cancellation = BackupCancellation { cancelRequested.get() },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    BackupRestoreResult.Rejected(BackupStorageFailure.READ_FAILED)
                }
                when (read) {
                    is BackupRestoreResult.Rejected ->
                        PreviewOutcome.StorageRejected(read.failure)
                    is BackupRestoreResult.Ready -> {
                        val document = read.preview.document
                        try {
                            // The adapter currently needs a concrete set; when
                            // the catalog is unavailable we discard its missing
                            // results below and keep a distinct unavailable
                            // state instead of claiming everything is missing.
                            when (val result = ProfileBackupAdapter.previewDocument(
                                document = document,
                                settings = settings,
                                installedPackages = installed ?: emptySet(),
                                personalWallpaperConfig = personalWallpaperConfig,
                            )) {
                                is ProfilePreviewResult.Ready -> {
                                    val preview = if (installed == null) {
                                        result.preview.copy(
                                            missingPackages = emptyList(),
                                            missingSelectedPackages = emptyList(),
                                            missingOrderPackages = emptyList(),
                                        )
                                    } else {
                                        result.preview
                                    }
                                    if (cancelRequested.get()) {
                                        cancelPersonalPreview(preview.personalWallpaperPreview)
                                        PreviewOutcome.StorageRejected(
                                            BackupStorageFailure.CANCELLED
                                        )
                                    } else {
                                        PreviewOutcome.Ready(
                                            preview = preview,
                                            packageCatalogAvailable = installed != null,
                                        )
                                    }
                                }
                                is ProfilePreviewResult.Rejected ->
                                    PreviewOutcome.PreviewRejected(result.error)
                            }
                        } finally {
                            document.profile.personalWallpaper?.fill(0)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            cancelled = cancelRequested.getAndSet(false)
            passwordSnapshot.fill('\u0000')
        }
        clearSecrets()
        if (cancelled) {
            (outcome as? PreviewOutcome.Ready)?.preview?.personalWallpaperPreview?.let {
                cancelPersonalPreview(it)
            }
            selectedUri = null
            _state.value = menuFor(
                BackupPurpose.Import,
                BackupMessage.info("השחזור בוטל. הפרופיל המקומי לא השתנה."),
            )
            return
        }
        when (outcome) {
            is PreviewOutcome.Ready -> {
                selectedUri = null
                _state.value = BackupUiState.Preview(
                    preview = outcome.preview,
                    packageCatalogAvailable = outcome.packageCatalogAvailable,
                )
            }
            is PreviewOutcome.StorageRejected -> {
                if (outcome.failure == BackupStorageFailure.CANCELLED) {
                    selectedUri = null
                    _state.value = menuFor(
                        BackupPurpose.Import,
                        BackupMessage.info("השחזור בוטל. הפרופיל המקומי לא השתנה."),
                    )
                } else if (outcome.failure == BackupStorageFailure.AUTHENTICATION_FAILED) {
                    // Keep the selected file so the owner can retry the password.
                    _state.value = BackupUiState.PasswordEntry(
                        purpose = BackupPurpose.Import,
                        message = BackupMessage.error(
                            "הסיסמה שגויה או שקובץ הגיבוי פגום. לא בוצע שינוי. אפשר לנסות שוב."
                        ),
                    )
                } else {
                    selectedUri = null
                    _state.value = menuFor(
                        BackupPurpose.Import,
                        BackupMessage.error(
                            BackupFailureText.importFailureMessage(outcome.failure)
                        ),
                    )
                }
            }
            is PreviewOutcome.PreviewRejected -> {
                val error = outcome.error
                if (error is ProfilePreviewError.BackupFormat &&
                    error.failure == BackupFailure.AUTHENTICATION_FAILED
                ) {
                    _state.value = BackupUiState.PasswordEntry(
                        purpose = BackupPurpose.Import,
                        message = BackupMessage.error(
                            "הסיסמה שגויה או שקובץ הגיבוי פגום. לא בוצע שינוי. אפשר לנסות שוב."
                        ),
                    )
                } else {
                    selectedUri = null
                    _state.value = menuFor(
                        BackupPurpose.Import,
                        BackupMessage.error(
                            BackupFailureText.profilePreviewErrorMessage(error)
                        ),
                    )
                }
            }
        }
    }

    private suspend fun runApply(preview: io.github.davidrotner.masach.backup.profile.ProfileImportPreview) {
        cancelRequested.set(false)
        val personalPreview = preview.personalWallpaperPreview
        val result = try {
            withContext(ioDispatcher) {
                if (cancelRequested.get()) {
                    cancelPersonalPreview(personalPreview)
                    ProfileImportApplyResult.Cancelled
                } else if (personalPreview == null) {
                    ProfileBackupAdapter.applyImport(preview, settings)
                } else {
                    val config = personalWallpaperConfig
                    if (config == null) {
                        ProfileImportApplyResult.PersonalWallpaperRejected(
                            PersonalWallpaperFailure.STORAGE_UNAVAILABLE
                        )
                    } else {
                        val confirmation = PhysicalOwnerConfirmation(
                            confirmationId = localConfirmationId(),
                            previewId = personalPreview.previewId,
                            roomId = personalPreview.roomId,
                            lifecycleId = personalPreview.lifecycleId,
                            imageId = personalPreview.imageId,
                            imageSha256 = personalPreview.sha256,
                            source = PhysicalInputSource.LOCAL_PHYSICAL_OK,
                            approved = true,
                            occurredAtMonotonicMs = config.monotonicClock.nowMs(),
                        )
                        ProfileBackupAdapter.applyImport(
                            preview = preview,
                            settings = settings,
                            personalWallpaperConfig = config,
                            localConfirmation = confirmation,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            cancelPersonalPreview(personalPreview)
            throw e
        } catch (_: Exception) {
            cancelPersonalPreview(personalPreview)
            ProfileImportApplyResult.StorageFailure
        }
        if (result !is ProfileImportApplyResult.Applied) {
            cancelPersonalPreview(personalPreview)
        }
        selectedUri = null
        clearSecrets()
        when (result) {
            is ProfileImportApplyResult.Applied -> {
                _state.value = BackupUiState.Restored(result.snapshot)
                onRestored(result.snapshot)
            }
            ProfileImportApplyResult.NoChanges -> {
                _state.value = menuFor(
                    BackupPurpose.Import,
                    BackupMessage.info(
                        "לא נמצאו שינויים ליישום. הפרופיל המקומי לא השתנה."
                    ),
                )
            }
            is ProfileImportApplyResult.StalePreview -> {
                _state.value = menuFor(
                    BackupPurpose.Import,
                    BackupMessage.error(
                        "הפרופיל המקומי השתנה מאז התצוגה המקדימה. לא בוצע שינוי. " +
                            "יש לפתוח את הגיבוי מחדש."
                    ),
                )
            }
            is ProfileImportApplyResult.Rejected -> {
                _state.value = menuFor(
                    BackupPurpose.Import,
                    BackupMessage.error(
                        "הגיבוי אינו עומד בכללי הפרופיל ולכן לא הוחלף " +
                            "(${BackupFailureText.validationSummary(result.errors)}). המצב הקודם נשמר."
                    ),
                )
            }
            ProfileImportApplyResult.Cancelled -> {
                _state.value = menuFor(
                    BackupPurpose.Import,
                    BackupMessage.info("השחזור בוטל. הפרופיל המקומי לא השתנה."),
                )
            }
            is ProfileImportApplyResult.PersonalWallpaperRejected -> {
                _state.value = menuFor(
                    BackupPurpose.Import,
                    BackupMessage.error(
                        "שחזור הרקע האישי נכשל " +
                            "(${BackupFailureText.personalWallpaperFailureMessage(result.failure)}). " +
                            "המצב הקודם נשמר."
                    ),
                )
            }
            ProfileImportApplyResult.StorageFailure -> {
                _state.value = menuFor(
                    BackupPurpose.Import,
                    BackupMessage.error(
                        "שמירת הפרופיל המקומי נכשלה. המצב הקודם נשמר."
                    ),
                )
            }
        }
    }

    private fun clearSecrets() {
        password.clear()
        confirmation.clear()
    }

    private sealed interface ExportOutcome {
        data class DocumentError(val error: ProfileExportError) : ExportOutcome
        data class Storage(val result: BackupExportResult) : ExportOutcome
    }

    private sealed interface PreviewOutcome {
        data class Ready(
            val preview: io.github.davidrotner.masach.backup.profile.ProfileImportPreview,
            val packageCatalogAvailable: Boolean,
        ) : PreviewOutcome
        data class StorageRejected(val failure: BackupStorageFailure) : PreviewOutcome
        data class PreviewRejected(val error: ProfilePreviewError) : PreviewOutcome
    }
}
