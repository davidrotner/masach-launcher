package io.github.davidrotner.masach.backup.storage

import android.content.Intent

/** Builds user-initiated Storage Access Framework intents for backup files. */
object BackupSafIntents {
    private const val EXTRA_TITLE = "android.intent.extra.TITLE"
    private const val EXTRA_MIME_TYPES = "android.intent.extra.MIME_TYPES"

    fun createExportIntent(
        suggestedName: String = BackupFileNaming.suggestedName(),
    ): Intent {
        val spec = BackupSafIntentSpecs.createExport(suggestedName)
        return Intent(spec.action).apply {
            spec.categories.forEach { addCategory(it) }
            type = spec.mimeType
            spec.title?.let { putExtra(EXTRA_TITLE, it) }
            if (spec.extraMimeTypes.isNotEmpty()) {
                putExtra(EXTRA_MIME_TYPES, spec.extraMimeTypes.toTypedArray())
            }
            // Deliberately no flags: no persistable URI grant and no broad access.
        }
    }

    fun createOpenIntent(): Intent {
        val spec = BackupSafIntentSpecs.createOpen()
        return Intent(spec.action).apply {
            spec.categories.forEach { addCategory(it) }
            type = spec.mimeType
            if (spec.extraMimeTypes.isNotEmpty()) {
                putExtra(EXTRA_MIME_TYPES, spec.extraMimeTypes.toTypedArray())
            }
            // Deliberately no flags: no persistable URI grant and no broad access.
        }
    }
}
