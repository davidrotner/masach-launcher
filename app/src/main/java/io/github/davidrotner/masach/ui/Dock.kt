package io.github.davidrotner.masach.ui

import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import android.content.ComponentName
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.graphics.drawable.toBitmap
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.util.Glyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val Columns = 6

internal enum class AppsLoadState { Loading, Loaded, Error }

internal enum class EmptyHomeAction(val label: String, val glyph: String) {
    PickApps("בחירת אפליקציות", "layers"),
    Settings("הגדרות", "gear"),
}

internal val EMPTY_HOME_ACTIONS = listOf(EmptyHomeAction.PickApps, EmptyHomeAction.Settings)

internal sealed interface HomeBody {
    data class Apps(val apps: List<AppEntry>) : HomeBody
    data class EmptySelection(val actions: List<EmptyHomeAction> = EMPTY_HOME_ACTIONS) : HomeBody
    data object Loading : HomeBody
    data object Error : HomeBody
    data object EmptyAll : HomeBody
}

/** Loading and errors stay distinct from an explicitly empty selected Home. */
internal fun homeBodyState(
    loadState: AppsLoadState,
    apps: List<AppEntry>,
    selection: Set<String>?,
): HomeBody = when {
    loadState == AppsLoadState.Loading -> HomeBody.Loading
    loadState == AppsLoadState.Error -> HomeBody.Error
    apps.isNotEmpty() -> HomeBody.Apps(apps)
    selection != null -> HomeBody.EmptySelection()
    else -> HomeBody.EmptyAll
}

internal fun moveEmptyActionFocus(index: Int, count: Int, direction: NavDirection): Int =
    moveGridIndex(index, count, count, direction, rtl = true)

internal fun canStartReorder(zone: Zone, appsCount: Int, reordering: Boolean): Boolean =
    zone == Zone.Dock && appsCount > 0 && !reordering

internal fun preservedFocusIndex(packageName: String?, apps: List<AppEntry>): Int {
    val index = packageName?.let { pkg -> apps.indexOfFirst { it.packageName == pkg } } ?: -1
    return if (index >= 0) index else 0
}

internal fun reorderCancelFocus(original: List<AppEntry>, moved: List<AppEntry>, movedIndex: Int): Int {
    val pkg = moved.getOrNull(movedIndex)?.packageName ?: return 0
    val index = original.indexOfFirst { it.packageName == pkg }
    return if (index >= 0) index else 0
}

internal fun orderedApps(catalog: List<AppEntry>, order: List<String>): List<AppEntry> {
    if (order.isEmpty()) return catalog
    val ranks = HashMap<String, Int>(order.size)
    order.forEachIndexed { index, pkg ->
        if (pkg !in ranks) ranks[pkg] = index
    }
    return catalog.sortedBy { ranks[it.packageName] ?: Int.MAX_VALUE }
}

/**
 * Keeps moved visible apps first, then missing/uninstalled order entries and
 * hidden installed apps in their previous relative order. New hidden installs
 * follow in catalog order. Selection state is managed separately.
 */
internal fun mergedOrderAfterReorder(
    previousOrder: List<String>,
    visibleAfter: List<AppEntry>,
    catalog: List<AppEntry>,
): List<String> {
    val visibleIds = visibleAfter.map { it.packageName }.distinct()
    val visibleSet = visibleIds.toSet()
    val result = LinkedHashSet<String>(visibleIds)
    previousOrder.forEach { pkg ->
        if (pkg !in visibleSet) result.add(pkg)
    }
    catalog.forEach { app ->
        if (app.packageName !in visibleSet) result.add(app.packageName)
    }
    return result.toList()
}

internal data class PickerState(
    val mode: SelectionMode,
    val selected: Set<String> = emptySet(),
)

internal enum class PickerHeader { Save, Mode }

internal data class PickerFocus(
    val header: PickerHeader? = PickerHeader.Save,
    val appIndex: Int = -1,
)

internal fun initialPickerState(currentSelection: Set<String>?): PickerState =
    if (currentSelection == null) {
        PickerState(SelectionMode.ALL)
    } else {
        PickerState(SelectionMode.SELECTED, currentSelection.toSet())
    }

internal fun pickerIsSelected(state: PickerState, packageName: String): Boolean =
    state.mode == SelectionMode.ALL || packageName in state.selected

internal fun pickerPreservedCount(state: PickerState, catalog: List<AppEntry>): Int {
    val installed = catalog.mapTo(HashSet()) { it.packageName }
    return state.selected.count { it !in installed }
}

internal fun togglePickerApp(
    state: PickerState,
    catalog: List<AppEntry>,
    packageName: String,
): PickerState {
    if (state.mode == SelectionMode.ALL) {
        val catalogIds = catalog.mapTo(LinkedHashSet()) { it.packageName }
        val preserved = state.selected.filterNot { it in catalogIds }.toSet()
        return PickerState(SelectionMode.SELECTED, (catalogIds - packageName) + preserved)
    }
    val next = if (packageName in state.selected) state.selected - packageName else state.selected + packageName
    return state.copy(selected = next)
}

internal fun togglePickerMode(state: PickerState, catalog: List<AppEntry>): PickerState {
    if (state.mode == SelectionMode.SELECTED) return state.copy(mode = SelectionMode.ALL)
    val catalogIds = catalog.mapTo(LinkedHashSet()) { it.packageName }
    val preserved = state.selected.filterNot { it in catalogIds }.toSet()
    return PickerState(SelectionMode.SELECTED, catalogIds + preserved)
}

internal fun pickerSelectionResult(state: PickerState): Set<String>? =
    if (state.mode == SelectionMode.ALL) null else state.selected.toSet()

internal fun pickerModeLabel(state: PickerState): String =
    if (state.mode == SelectionMode.ALL) "כל האפליקציות" else "בחירה ידנית"

internal fun pickerSelectedCount(state: PickerState, catalog: List<AppEntry>): Int =
    catalog.count { pickerIsSelected(state, it.packageName) }

internal fun movePickerFocus(
    focus: PickerFocus,
    catalogSize: Int,
    direction: NavDirection,
): PickerFocus {
    if (focus.header != null) {
        return when (direction) {
            NavDirection.Left -> if (focus.header == PickerHeader.Mode) {
                PickerFocus(PickerHeader.Save, -1)
            } else focus
            NavDirection.Right -> if (focus.header == PickerHeader.Save) {
                PickerFocus(PickerHeader.Mode, -1)
            } else focus
            NavDirection.Up -> focus
            NavDirection.Down -> if (catalogSize > 0) PickerFocus(null, 0) else focus
        }
    }
    val index = focus.appIndex.coerceIn(0, (catalogSize - 1).coerceAtLeast(0))
    return when (direction) {
        NavDirection.Left -> PickerFocus(PickerHeader.Save, -1)
        NavDirection.Right -> focus
        NavDirection.Up -> if (index == 0) PickerFocus(PickerHeader.Save, -1) else PickerFocus(null, index - 1)
        NavDirection.Down -> if (index < catalogSize - 1) PickerFocus(null, index + 1) else focus
    }
}

internal fun homeStatusLabel(body: HomeBody, index: Int): String = when (body) {
    is HomeBody.Apps -> "${if (body.apps.isEmpty()) 0 else index + 1} מתוך ${body.apps.size}"
    is HomeBody.EmptySelection -> body.actions.getOrNull(index)?.label.orEmpty()
    HomeBody.Loading -> "טוען אפליקציות"
    HomeBody.Error -> "הטעינה נכשלה"
    HomeBody.EmptyAll -> "0 מתוך 0"
}

internal fun visibleStart(focus: IntState) = derivedStateOf(structuralEqualityPolicy()) {
    (focus.intValue / Columns - 1).coerceAtLeast(0) * Columns
}

internal fun tileFocused(focus: IntState, slot: Int) = derivedStateOf(structuralEqualityPolicy()) {
    focus.intValue == slot
}

internal fun focusedApp(apps: List<AppEntry>, focus: IntState) = derivedStateOf(structuralEqualityPolicy()) {
    apps.getOrNull(focus.intValue)
}

internal fun dockStatus(apps: List<AppEntry>, focus: IntState) = derivedStateOf(structuralEqualityPolicy()) {
    val index = focus.intValue
    "${if (apps.isEmpty()) 0 else index + 1} מתוך ${apps.size}"
}

internal fun moveRow(index: Int, delta: Int, count: Int): Int {
    val row = index / Columns + delta
    return if (row < 0 || row * Columns >= count) index
    else minOf(index + delta * Columns, count - 1)
}

internal data class Artwork(val image: ImageBitmap, val tint: Color)
private val images = object : LruCache<Pair<AppEntry, Boolean>, Artwork>(2 * 1024 * 1024) {
    override fun sizeOf(key: Pair<AppEntry, Boolean>, value: Artwork) =
        value.image.width * value.image.height * 4
}

@Composable
internal fun artwork(app: AppEntry, banner: Boolean): Artwork? = key(app, banner) {
    val pm = LocalContext.current.packageManager
    val id = app to banner
    var art by remember(id) { mutableStateOf(images.get(id)) }
    if (art == null) LaunchedEffect(id) {
        art = withContext(Dispatchers.IO) {
            runCatching {
                val info = pm.getActivityInfo(ComponentName(app.packageName, app.activityName), 0)
                val drawable = if (banner) info.loadBanner(pm) ?: info.loadIcon(pm) else info.loadIcon(pm)
                val ratio = (drawable.intrinsicWidth.toFloat() / drawable.intrinsicHeight.coerceAtLeast(1)).coerceIn(0.5f, 2f)
                val w = if (banner) minOf(320, (230 * ratio).toInt()) else 96
                val bmp = drawable.toBitmap(w, (w / ratio).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
                val tint = (0 until 100).map {
                    Color(bmp.getPixel(it % 10 * bmp.width / 10, it / 10 * bmp.height / 10))
                }.maxByOrNull { (maxOf(it.red,it.green,it.blue) - minOf(it.red,it.green,it.blue)) * it.alpha }
                Artwork(bmp.asImageBitmap(), tint?.takeIf { it.alpha > .5f } ?: Palette.Champagne)
                    .also { images.put(id, it) }
            }.getOrNull()
        }
    }
    art
}

@Composable
internal fun AppGrid(body: HomeBody, focus: IntState, preview: State<Artwork?>) {
    val d = LocalDesign.current
    Column(Modifier.fillMaxWidth().padding(horizontal = d.px(104f)).padding(top = d.px(298f))) {
        when (body) {
            is HomeBody.Apps -> {
                PreviewHeader(body.apps, focus, preview)
                Spacer(Modifier.height(d.px(48f)))
                AppRows(body.apps, focus)
            }
            is HomeBody.EmptySelection -> {
                EmptySelectionHeader()
                Spacer(Modifier.height(d.px(48f)))
                EmptySelectionActions(body.actions, focus)
            }
            HomeBody.Loading -> HomeMessage(
                title = "טוען אפליקציות…",
                detail = "רגע אחד, רשימת האפליקציות נטענת.",
            )
            HomeBody.Error -> HomeMessage(
                title = "טעינת האפליקציות נכשלה",
                detail = "OK לניסיון חוזר · MENU או למעלה למרכז השליטה",
            )
            HomeBody.EmptyAll -> HomeMessage(
                title = "אין אפליקציות להצגה",
                detail = "לא נמצאו אפליקציות להציג במכשיר.",
            )
        }
    }
}

@Composable
private fun EmptySelectionHeader() {
    val d = LocalDesign.current
    Column(
        Modifier.fillMaxWidth().height(d.px(237f)),
        verticalArrangement = Arrangement.Center,
    ) {
        T("האפליקציות שלי", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f)), color = Palette.Champagne)
        Spacer(Modifier.height(d.px(10f)))
        T("לא נבחרו אפליקציות", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(64f)), color = Color.White)
        Spacer(Modifier.height(d.px(12f)))
        T(
            "בחרו אפליקציות שיופיעו כאן. שאר האפליקציות נשארות מוסתרות.",
            TextStyle(fontFamily = HebrewFont, fontSize = d.sp(28f)),
            color = Palette.HintText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EmptySelectionActions(actions: List<EmptyHomeAction>, focus: IntState) {
    val d = LocalDesign.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.px(20f))) {
        actions.forEachIndexed { index, action ->
            val focused = remember(focus, index) { tileFocused(focus, index) }
            Row(
                Modifier
                    .weight(1f)
                    .height(d.px(177f))
                    .drawBehind {
                        val active = focused.value
                        val radius = d.px(30f).toPx()
                        val stroke = d.px(if (active) 5f else 1f).toPx().coerceAtLeast(1f)
                        val inset = stroke / 2
                        drawRoundRect(
                            if (active) Color(0xAA544C49) else Color(0xB2181720),
                            cornerRadius = CornerRadius(radius),
                        )
                        drawRoundRect(
                            if (active) Color.White else Color(0x40FFFFFF),
                            Offset(inset, inset),
                            Size(size.width - stroke, size.height - stroke),
                            CornerRadius(radius - inset),
                            style = Stroke(stroke),
                        )
                    }
                    .padding(horizontal = d.px(26f)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.px(24f)),
            ) {
                Glyph(name = action.glyph, size = d.px(72f), color = if (focused.value) Color.White else Palette.Text)
                Column(Modifier.weight(1f)) {
                    T(
                        action.label,
                        TextStyle(fontFamily = HebrewFont, fontSize = d.sp(34f)),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(d.px(6f)))
                    T(
                        when (action) {
                            EmptyHomeAction.PickApps -> "בחירת מה יופיע במסך הבית"
                            EmptyHomeAction.Settings -> "פתיחת הגדרות המערכת"
                        },
                        TextStyle(fontFamily = HebrewFont, fontSize = d.sp(23f)),
                        color = Palette.HintText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeMessage(title: String, detail: String) {
    val d = LocalDesign.current
    Column(
        Modifier.fillMaxWidth().height(d.px(237f)),
        verticalArrangement = Arrangement.Center,
    ) {
        T("האפליקציות שלי", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f)), color = Palette.Champagne)
        Spacer(Modifier.height(d.px(10f)))
        T(title, TextStyle(fontFamily = HebrewFont, fontSize = d.sp(64f)), color = Color.White, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(d.px(12f)))
        T(detail, TextStyle(fontFamily = HebrewFont, fontSize = d.sp(28f)), color = Palette.HintText,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// Keep focus and banner reads out of AppGrid and AppRows; only the header updates.
@Composable
private fun PreviewHeader(apps: List<AppEntry>, focus: IntState, preview: State<Artwork?>) {
    val d = LocalDesign.current
    val app by remember(apps, focus) { focusedApp(apps, focus) }
    Row(Modifier.fillMaxWidth().height(d.px(237f)), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            T("האפליקציות שלי", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f)), color = Palette.Champagne)
            T(app?.label ?: "אין אפליקציות להצגה", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(84f)),
                color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        preview.value?.let {
            Image(it.image, null, Modifier.width(d.px(660f)).height(d.px(230f)))
        }
    }
}

// A focus change within a page only needs new highlight paint, not row layout.
@Composable
private fun AppRows(apps: List<AppEntry>, focus: IntState) {
    val d = LocalDesign.current
    val first by remember(focus) { visibleStart(focus) }
    repeat(2) { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.px(20f))) {
            repeat(Columns) { col ->
                val i = first + row * Columns + col
                val entry = apps.getOrNull(i)
                if (entry == null) Spacer(Modifier.weight(1f))
                else key(entry.packageName) {
                    val focused = remember(focus, i) { tileFocused(focus, i) }
                    Column(Modifier.weight(1f).height(d.px(177f))
                        .drawBehind {
                            val active = focused.value
                            val radius = d.px(30f).toPx()
                            val stroke = d.px(if (active) 5f else 1f).toPx().coerceAtLeast(1f)
                            val inset = stroke / 2
                            drawRoundRect(
                                if (active) Color(0xAA544C49) else Color(0xB2181720),
                                cornerRadius = CornerRadius(radius),
                            )
                            drawRoundRect(
                                if (active) Color.White else Color(0x40FFFFFF),
                                Offset(inset, inset),
                                Size(size.width - stroke, size.height - stroke),
                                CornerRadius(radius - inset),
                                style = Stroke(stroke),
                            )
                        }
                        .padding(horizontal = d.px(12f)),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        val icon = artwork(entry, false)
                        if (icon != null) Image(icon.image, null, Modifier.size(d.px(94f)))
                        else Glyph(name = entry.glyph, size = d.px(94f), color = Palette.Text)
                        Spacer(Modifier.height(d.px(10f)))
                        T(entry.label, TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)),
                            color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.height(d.px(22f)))
    }
}

internal fun <T> moved(items: List<T>, from: Int, to: Int) =
    items.toMutableList().apply { add(to, removeAt(from)) }.toList()

@Composable
fun TaskScreen(tasks: List<AppEntry>, running: Set<String>, index: Int, selectedAction: Int) {
    val d = LocalDesign.current
    val pos = index.coerceAtMost(tasks.lastIndex)
    val start = (pos - 5).coerceAtLeast(0)
    val current = tasks.getOrNull(pos)
    ScreenFrame(
        title = "אפליקציות פתוחות",
        crumb = null,
        list = {
            if (tasks.isEmpty()) {
                T("אין כרגע אפליקציות להצגה", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(32f)), color = Palette.HintText)
            }
            tasks.drop(start).take(7).forEachIndexed { offset, app ->
                ScreenRow(
                    icon = null,
                    label = app.label,
                    focused = start + offset == pos,
                    status = if (app.packageName in running) "פתוחה" else null,
                    leading = { AppIconSmall(app) },
                )
            }
        },
        stage = {
            if (current != null) {
                StageHeader(
                    eyebrow = current.label,
                    title = current.label,
                    body = "ימינה ושמאלה לבחירת פעולה · OK לאישור",
                )
                Box(
                    Modifier.size(d.px(240f)).clip(RoundedCornerShape(d.px(48f))).background(Color(0x14FFFFFF)),
                    contentAlignment = Alignment.Center,
                ) {
                    artwork(current, false)?.let { Image(it.image, null, Modifier.size(d.px(170f))) }
                }
                Spacer(Modifier.height(d.px(40f)))
                Row(horizontalArrangement = Arrangement.spacedBy(d.px(20f))) {
                    taskActions(android.os.Build.VERSION.SDK_INT).forEachIndexed { action, label ->
                        KitPill(label, selectedAction == action)
                    }
                }
            }
        },
    )
}

@Composable
private fun AppIconSmall(app: AppEntry) {
    val d = LocalDesign.current
    Box(Modifier.size(d.px(56f)), contentAlignment = Alignment.Center) {
        val art = artwork(app, false)
        if (art != null) {
            Image(art.image, null, Modifier.fillMaxSize())
        } else {
            T(app.glyph, TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f)), color = Palette.Text)
        }
    }
}

internal fun homeApps(
    catalog: List<AppEntry>,
    selection: Set<String>?,
    hiddenPackages: Set<String> = emptySet(),
): List<AppEntry> = catalog.filter { app ->
    (selection == null || app.packageName in selection) && app.packageName !in hiddenPackages
}

@Composable
internal fun AppPicker(catalog: List<AppEntry>, state: PickerState, focus: PickerFocus) {
    val d = LocalDesign.current
    val focusedApp = if (focus.header == null) focus.appIndex else -1
    val start = if (focusedApp >= 0) (focusedApp - 6).coerceAtLeast(0) else 0
    val stageApp = catalog.getOrNull(if (focusedApp >= 0) focusedApp else 0)
    ScreenFrame(
        title = "מסך הבית",
        crumb = "הגדרות",
        list = {
            if (catalog.isEmpty()) {
                T("לא נמצאו אפליקציות לבחירה", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(32f)), color = Palette.HintText)
            }
            catalog.drop(start).take(7).forEachIndexed { offset, app ->
                val selected = pickerIsSelected(state, app.packageName)
                ScreenRow(
                    icon = null,
                    label = app.label,
                    focused = focus.header == null && focus.appIndex == start + offset,
                    status = if (selected) "מוצגת" else "מוסתרת",
                    dim = !selected,
                    leading = { AppIconSmall(app) },
                )
            }
        },
        stage = {
            val selected = stageApp != null && pickerIsSelected(state, stageApp.packageName)
            if (stageApp != null && focusedApp >= 0) {
                StageHeader(
                    eyebrow = stageApp.label,
                    title = if (selected) "מוצגת במסך הבית" else "מוסתרת",
                    body = if (selected) "OK להסתרה" else "OK להצגה במסך הבית",
                    mark = if (selected) MarkTone.Ok else null,
                )
                Box(
                    Modifier
                        .size(d.px(240f))
                        .clip(RoundedCornerShape(d.px(48f)))
                        .background(Color(0x14FFFFFF))
                        .graphicsLayer { alpha = if (selected) 1f else 0.4f },
                    contentAlignment = Alignment.Center,
                ) {
                    artwork(stageApp, false)?.let { Image(it.image, null, Modifier.size(d.px(170f))) }
                }
                Spacer(Modifier.height(d.px(40f)))
            } else {
                StageHeader(
                    eyebrow = "מסך הבית",
                    title = "${pickerSelectedCount(state, catalog)} מתוך ${catalog.size}",
                    body = "OK לבחירה",
                )
            }
            T("שמאלה לשמירה", TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
                color = Palette.HintText.copy(alpha = 0.7f))
            Spacer(Modifier.height(d.px(14f)))
            Row(horizontalArrangement = Arrangement.spacedBy(d.px(20f))) {
                KitPill(pickerModeLabel(state), focus.header == PickerHeader.Mode)
                KitPill("שמירה · ${pickerSelectedCount(state, catalog)} מתוך ${catalog.size}",
                    focus.header == PickerHeader.Save)
            }
        },
    )
}

internal fun taskActions(api: Int) = if (api >= 34) {
    listOf("פתיחה", "הגדרות עצירה")
} else {
    listOf("פתיחה", "סגירת רקע", "הגדרות עצירה")
}
