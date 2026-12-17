package io.github.davidrotner.masach.backup.storage

/**
 * Platform-free description of the two Storage Access Framework requests.
 *
 * Kept separate from [BackupSafIntents] so the action, category, MIME and title
 * rules can be unit-tested on the JVM without Android framework stubs.
 */
data class BackupSafIntentSpec(
    val action: String,
    val categories: List<String>,
    val mimeType: String,
    val extraMimeTypes: List<String> = emptyList(),
    val title: String? = null,
)

object BackupSafIntentSpecs {
    const val ACTION_CREATE_DOCUMENT = "android.intent.action.CREATE_DOCUMENT"
    const val ACTION_OPEN_DOCUMENT = "android.intent.action.OPEN_DOCUMENT"
    const val CATEGORY_OPENABLE = "android.intent.category.OPENABLE"

    /**
     * User-initiated creation of a brand-new document. There is no
     * persistable-permission flag and no broad storage permission.
     */
    fun createExport(suggestedName: String = BackupFileNaming.suggestedName()): BackupSafIntentSpec =
        BackupSafIntentSpec(
            action = ACTION_CREATE_DOCUMENT,
            categories = listOf(CATEGORY_OPENABLE),
            mimeType = BackupFileNaming.FALLBACK_MIME_TYPE,
            title = BackupFileNaming.sanitizeSuggestedName(suggestedName),
        )

    /**
     * User-initiated opening of an existing document. The picker may show
     * other files, but the bytes are still bounded and strictly validated.
     */
    fun createOpen(): BackupSafIntentSpec =
        BackupSafIntentSpec(
            action = ACTION_OPEN_DOCUMENT,
            categories = listOf(CATEGORY_OPENABLE),
            mimeType = "*/*",
            extraMimeTypes = listOf(
                BackupFileNaming.FALLBACK_MIME_TYPE,
                BackupFileNaming.MIME_TYPE,
            ),
        )
}
