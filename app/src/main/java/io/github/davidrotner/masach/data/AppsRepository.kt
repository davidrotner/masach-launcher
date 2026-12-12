package io.github.davidrotner.masach.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import io.github.davidrotner.masach.model.AppEntry

/**
 * Reads the launchable apps once per resume and picks the eight that belong in
 * the dock. Known packages keep a fixed order; anything else follows by name.
 * There is no online lookup and no logo download: a tile is a glyph plus a label.
 */
class AppsRepository(private val context: Context) {

    fun load(limit: Int = DOCK_SLOTS): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved: List<ResolveInfo> = runCatching {
            pm.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())

        val self = context.packageName
        val seen = HashSet<String>()
        val entries = resolved.asSequence()
            .mapNotNull { info ->
                val pkg = info.activityInfo?.applicationInfo?.packageName ?: return@mapNotNull null
                val name = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg.isEmpty() || pkg == self || !seen.add(pkg)) return@mapNotNull null
                val label = runCatching {
                    info.activityInfo?.applicationInfo?.loadLabel(pm)?.toString()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: name.substringAfterLast('.')
                AppEntry(packageName = pkg, label = label, glyph = glyphFor(pkg))
            }
            .sortedWith(compareBy({ rank(it.packageName) }, { it.label }))
            .take(limit)
            .toList()

        return entries
    }

    /** Returns true when an activity was actually started. */
    fun launch(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun rank(pkg: String): Int {
        val index = PREFERRED.indexOfFirst { it.contains(pkg) }
        return if (index >= 0) index else PREFERRED.size
    }

    private fun glyphFor(pkg: String): String = when {
        KNOWN.any { pkg in it.value } -> KNOWN.entries.first { pkg in it.value }.key
        else -> "generic"
    }

    companion object {
        const val DOCK_SLOTS = 8

        /** Order of the dock. Packages are matched by containment, so vendor variants line up. */
        private val PREFERRED = listOf(
            listOf("com.netflix.ninja", "com.netflix.mediaclient", "com.netflix"),
            listOf("com.stremio"),
            listOf("com.google.android.youtube"),
            listOf("com.spotify"),
            listOf("com.android.documentsui", "com.google.android.videos", "org.videolan.vlc"),
            listOf("org.xbmc.kodi"),
            listOf("com.android.chrome", "org.mozilla.tv.firefox", "com.android.browser", "com.brave.browser"),
            listOf("com.android.tv.settings", "com.android.settings"),
        )

        private val KNOWN: Map<String, List<String>> = mapOf(
            "film" to listOf("com.netflix"),
            "layers" to listOf("com.stremio"),
            "screen" to listOf("com.google.android.youtube"),
            "music" to listOf("com.spotify"),
            "folder" to listOf("com.android.documentsui", "com.google.android.videos", "org.videolan.vlc"),
            "tv" to listOf("org.xbmc.kodi"),
            "globe" to listOf("com.android.chrome", "org.mozilla.tv.firefox", "com.android.browser", "com.brave.browser"),
            "gear" to listOf("com.android.tv.settings", "com.android.settings"),
        )
    }
}
