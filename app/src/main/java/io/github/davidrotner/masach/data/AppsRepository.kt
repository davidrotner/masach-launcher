package io.github.davidrotner.masach.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import io.github.davidrotner.masach.model.AppEntry

/**
 * Finds the apps that belong in the dock.
 *
 * TV apps are inconsistent: some declare CATEGORY_LAUNCHER, many declare only
 * CATEGORY_LEANBACK_LAUNCHER. We query both and keep one entry per package,
 * preferring the leanback activity, then launch that exact component. Known
 * packages keep a fixed order; the rest follow by label.
 */
class AppsRepository(private val context: Context) {

    internal fun settingsComponent(): ComponentName? =
        Intent(android.provider.Settings.ACTION_SETTINGS).resolveActivity(context.packageManager)

    fun load(): List<AppEntry> {
        val pm = context.packageManager
        val self = context.packageName
        val chosen = LinkedHashMap<String, Pair<AppEntry, Boolean>>()

        for (category in CATEGORIES) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            val resolved: List<ResolveInfo> = runCatching {
                pm.queryIntentActivities(intent, 0)
            }.getOrDefault(emptyList())

            for (info in resolved) {
                val activityInfo = info.activityInfo ?: continue
                val pkg = activityInfo.packageName ?: continue
                if (pkg == self || pkg == "com.google.android.tvlauncher") continue

                val leanback = category == CATEGORY_LEANBACK
                val previous = chosen[pkg]
                if (previous != null && (previous.second || !leanback)) continue

                val label = runCatching { activityInfo.loadLabel(pm)?.toString() }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                    ?: pkg.substringAfterLast('.')

                chosen[pkg] = AppEntry(
                    packageName = pkg,
                    activityName = activityInfo.name,
                    label = label,
                    glyph = glyphFor(pkg),
                ) to leanback
            }
        }

        val settings = settingsComponent()
        val result = chosen.values
            .map { it.first }
            .sortedWith(compareBy({ rank(it.packageName) }, { it.label }))
            .toMutableList()
        if (settings != null) {
            result.removeAll { it.packageName == settings.packageName }
            result.add(minOf(5, result.size), AppEntry(settings.packageName, settings.className,
                "הגדרות", "gear", systemSettings = true))
        }
        return result
    }

    /** Returns true when an activity was actually started. */
    fun launch(app: AppEntry): Boolean {
        val explicit = Intent(if (app.systemSettings) android.provider.Settings.ACTION_SETTINGS else Intent.ACTION_MAIN)
            .setComponent(ComponentName(app.packageName, app.activityName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(explicit) }.isSuccess) return true

        val fallback = context.packageManager.getLaunchIntentForPackage(app.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return false
        return runCatching { context.startActivity(fallback) }.isSuccess
    }

    private fun rank(pkg: String): Int {
        val index = PREFERRED.indexOfFirst { it.any { known -> pkg.contains(known) } }
        return if (index >= 0) index else PREFERRED.size
    }

    private fun glyphFor(pkg: String): String =
        KNOWN.entries.firstOrNull { (_, packages) -> packages.any { pkg.contains(it) } }?.key
            ?: "generic"

    companion object {

        private const val CATEGORY_LEANBACK = "android.intent.category.LEANBACK_LAUNCHER"
        private val CATEGORIES = listOf(Intent.CATEGORY_LAUNCHER, CATEGORY_LEANBACK)

        /** Order of the dock. Packages are matched by containment, so vendor variants line up. */
        private val PREFERRED = listOf(
            listOf("com.netflix.ninja", "com.netflix.mediaclient", "com.netflix"),
            listOf("com.stremio"),
            listOf("com.google.android.youtube", "com.google.android.tv"),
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
