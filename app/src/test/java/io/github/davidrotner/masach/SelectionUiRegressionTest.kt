package io.github.davidrotner.masach

import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.ui.AppsLoadState
import io.github.davidrotner.masach.ui.EmptyHomeAction
import io.github.davidrotner.masach.ui.HomeBody
import io.github.davidrotner.masach.ui.HomeInputMode
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.OkDownDecision
import io.github.davidrotner.masach.ui.OkLongPressState
import io.github.davidrotner.masach.ui.OkPressTarget
import io.github.davidrotner.masach.ui.OkUpDecision
import io.github.davidrotner.masach.ui.PickerFocus
import io.github.davidrotner.masach.ui.PickerHeader
import io.github.davidrotner.masach.ui.Zone
import io.github.davidrotner.masach.ui.canStartReorder
import io.github.davidrotner.masach.ui.cancelPending
import io.github.davidrotner.masach.ui.homeBodyState
import io.github.davidrotner.masach.ui.homeStatusLabel
import io.github.davidrotner.masach.ui.initialPickerState
import io.github.davidrotner.masach.ui.mergedOrderAfterReorder
import io.github.davidrotner.masach.ui.moveEmptyActionFocus
import io.github.davidrotner.masach.ui.movePickerFocus
import io.github.davidrotner.masach.ui.onOkDown
import io.github.davidrotner.masach.ui.onOkTimer
import io.github.davidrotner.masach.ui.onOkUp
import io.github.davidrotner.masach.ui.orderedApps
import io.github.davidrotner.masach.ui.pickerIsSelected
import io.github.davidrotner.masach.ui.pickerModeLabel
import io.github.davidrotner.masach.ui.pickerPreservedCount
import io.github.davidrotner.masach.ui.pickerSelectedCount
import io.github.davidrotner.masach.ui.pickerSelectionResult
import io.github.davidrotner.masach.ui.preservedFocusIndex
import io.github.davidrotner.masach.ui.reorderCancelFocus
import io.github.davidrotner.masach.ui.togglePickerApp
import io.github.davidrotner.masach.ui.togglePickerMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionUiRegressionTest {
    private fun app(pkg: String) =
        AppEntry(pkg, "$pkg.MainActivity", pkg.substringAfterLast('.'), "generic")

    private fun catalog(vararg packages: String): List<AppEntry> = packages.map(::app)

    @Test
    fun loadingAndErrorStayDistinctFromExplicitEmptySelection() {
        val installed = catalog("com.example.a")

        assertTrue(homeBodyState(AppsLoadState.Loading, emptyList(), emptySet()) is HomeBody.Loading)
        assertTrue(homeBodyState(AppsLoadState.Error, emptyList(), emptySet()) is HomeBody.Error)
        assertTrue(homeBodyState(AppsLoadState.Loading, emptyList(), null) is HomeBody.Loading)
        assertTrue(homeBodyState(AppsLoadState.Error, emptyList(), null) is HomeBody.Error)
        assertTrue(homeBodyState(AppsLoadState.Loaded, emptyList(), null) is HomeBody.EmptyAll)

        val empty = homeBodyState(AppsLoadState.Loaded, emptyList(), emptySet()) as HomeBody.EmptySelection
        assertEquals(listOf("בחירת אפליקציות", "הגדרות"), empty.actions.map { it.label })
        assertEquals(EmptyHomeAction.PickApps, empty.actions[0])
        assertEquals(EmptyHomeAction.Settings, empty.actions[1])

        val onlyUninstalled = homeBodyState(AppsLoadState.Loaded, emptyList(), setOf("com.removed"))
        assertTrue(onlyUninstalled is HomeBody.EmptySelection)

        val visible = homeBodyState(AppsLoadState.Loaded, installed, setOf("com.example.a"))
        assertTrue(visible is HomeBody.Apps && visible.apps == installed)
        val all = homeBodyState(AppsLoadState.Loaded, installed, null)
        assertTrue(all is HomeBody.Apps && all.apps == installed)
    }

    @Test
    fun emptySelectionActionsAreReachableWithRtlDpadAndNeverReorder() {
        assertEquals(1, moveEmptyActionFocus(0, 2, NavDirection.Left))
        assertEquals(1, moveEmptyActionFocus(1, 2, NavDirection.Left))
        assertEquals(0, moveEmptyActionFocus(1, 2, NavDirection.Right))
        assertEquals(0, moveEmptyActionFocus(0, 2, NavDirection.Right))
        assertEquals(0, moveEmptyActionFocus(5, 2, NavDirection.Left))

        val empty = HomeBody.EmptySelection()
        assertEquals("בחירת אפליקציות", homeStatusLabel(empty, 0))
        assertEquals("הגדרות", homeStatusLabel(empty, 1))
        assertEquals("טוען אפליקציות", homeStatusLabel(HomeBody.Loading, 0))
        assertEquals("הטעינה נכשלה", homeStatusLabel(HomeBody.Error, 0))

        assertFalse(canStartReorder(Zone.Dock, appsCount = 0, reordering = false))
        assertTrue(canStartReorder(Zone.Dock, appsCount = 1, reordering = false))
        assertFalse(canStartReorder(Zone.Dock, appsCount = 3, reordering = true))
        assertFalse(canStartReorder(Zone.Rail, appsCount = 3, reordering = false))
    }

    @Test
    fun pickerInitializesExplicitAllOrSelectedIncludingEmptyAndUninstalled() {
        val all = initialPickerState(null)
        assertEquals(SelectionMode.ALL, all.mode)
        assertNull(pickerSelectionResult(all))
        assertTrue(pickerIsSelected(all, "com.anything"))
        assertEquals("כל האפליקציות", pickerModeLabel(all))

        val empty = initialPickerState(emptySet())
        assertEquals(SelectionMode.SELECTED, empty.mode)
        val emptyResult = pickerSelectionResult(empty)
        assertNotNull(emptyResult)
        assertTrue(emptyResult!!.isEmpty())
        assertFalse(pickerIsSelected(empty, "com.example.a"))
        assertEquals("בחירה ידנית", pickerModeLabel(empty))

        val selected = initialPickerState(setOf("com.example.a", "com.removed"))
        assertEquals(SelectionMode.SELECTED, selected.mode)
        assertEquals(setOf("com.example.a", "com.removed"), pickerSelectionResult(selected))
        assertFalse(pickerIsSelected(selected, "com.new"))
    }

    @Test
    fun pickerTogglesPreserveUninstalledIdsAndKeepNewAppsHiddenInSelectedMode() {
        val installed = catalog("com.example.a", "com.new")
        val initial = initialPickerState(setOf("com.example.a", "com.removed"))
        assertFalse(pickerIsSelected(initial, "com.new"))

        val enabledNew = togglePickerApp(initial, installed, "com.new")
        assertEquals(setOf("com.example.a", "com.new", "com.removed"), pickerSelectionResult(enabledNew))
        assertEquals(1, pickerPreservedCount(enabledNew, installed))

        val withoutA = togglePickerApp(enabledNew, installed, "com.example.a")
        assertEquals(setOf("com.new", "com.removed"), pickerSelectionResult(withoutA))
        val removedLastInstalled = togglePickerApp(withoutA, installed, "com.new")
        assertEquals(setOf("com.removed"), pickerSelectionResult(removedLastInstalled))
        assertFalse(pickerIsSelected(removedLastInstalled, "com.example.a"))
        assertFalse(pickerIsSelected(removedLastInstalled, "com.new"))

        val none = initialPickerState(emptySet())
        assertEquals(0, pickerSelectedCount(none, installed))
        val noneResult = pickerSelectionResult(none)
        assertNotNull(noneResult)
        assertTrue(noneResult!!.isEmpty())
    }

    @Test
    fun pickerModeToggleIsExplicitAllVersusSelectedAndSelectedAllStillHidesNewApps() {
        val installed = catalog("com.example.a", "com.new")
        val selected = initialPickerState(setOf("com.example.a", "com.removed"))
        val all = togglePickerMode(selected, installed)
        assertEquals(SelectionMode.ALL, all.mode)
        assertNull(pickerSelectionResult(all))
        assertTrue(pickerIsSelected(all, "com.new"))
        assertEquals(2, pickerSelectedCount(all, installed))

        val backToSelected = togglePickerMode(all, installed)
        assertEquals(SelectionMode.SELECTED, backToSelected.mode)
        assertEquals(
            setOf("com.example.a", "com.new", "com.removed"),
            pickerSelectionResult(backToSelected),
        )

        val uncheckFromAll = togglePickerApp(initialPickerState(null), installed, "com.example.a")
        assertEquals(SelectionMode.SELECTED, uncheckFromAll.mode)
        assertEquals(setOf("com.new"), pickerSelectionResult(uncheckFromAll))

        val allWithPreserved = togglePickerMode(initialPickerState(setOf("com.example.a", "com.removed")), installed)
        val uncheckNewFromAll = togglePickerApp(allWithPreserved, installed, "com.new")
        assertEquals(setOf("com.example.a", "com.removed"), pickerSelectionResult(uncheckNewFromAll))

        val selectedAll = togglePickerApp(
            togglePickerApp(initialPickerState(null), installed, "com.example.a"),
            installed,
            "com.example.a",
        )
        assertEquals(SelectionMode.SELECTED, selectedAll.mode)
        val selectedAllResult = pickerSelectionResult(selectedAll)
        assertNotNull(selectedAllResult)
        assertEquals(setOf("com.example.a", "com.new"), selectedAllResult)
    }

    @Test
    fun pickerFocusFollowsRtlHeaderAndRowsWithoutLosingOldLeftToSaveBehavior() {
        val save = PickerFocus()
        val mode = movePickerFocus(save, 3, NavDirection.Right)
        assertEquals(PickerFocus(PickerHeader.Mode, -1), mode)
        assertEquals(save, movePickerFocus(mode, 3, NavDirection.Left))
        assertEquals(mode, movePickerFocus(mode, 3, NavDirection.Right))
        assertEquals(save, movePickerFocus(save, 3, NavDirection.Left))

        val firstApp = movePickerFocus(save, 3, NavDirection.Down)
        assertEquals(PickerFocus(null, 0), firstApp)
        assertEquals(save, movePickerFocus(firstApp, 3, NavDirection.Up))
        assertEquals(PickerFocus(null, 2), movePickerFocus(PickerFocus(null, 1), 3, NavDirection.Down))
        assertEquals(PickerFocus(null, 2), movePickerFocus(PickerFocus(null, 2), 3, NavDirection.Down))
        assertEquals(PickerFocus(null, 1), movePickerFocus(PickerFocus(null, 2), 3, NavDirection.Up))
        assertEquals(save, movePickerFocus(PickerFocus(null, 2), 3, NavDirection.Left))
        assertEquals(PickerFocus(null, 2), movePickerFocus(PickerFocus(null, 2), 3, NavDirection.Right))
        assertEquals(save, movePickerFocus(save, 0, NavDirection.Down))
        assertEquals(save, movePickerFocus(firstApp, 0, NavDirection.Up))
    }

    @Test
    fun reorderPreservesMissingAndHiddenRelativeOrderAndKeepsUninstalledIds() {
        val installed = catalog(
            "com.example.a",
            "com.example.b",
            "com.hidden1",
            "com.hidden2",
            "com.unorderedHidden",
        )
        val previousOrder = listOf(
            "com.removed1",
            "com.hidden1",
            "com.example.a",
            "com.removed2",
            "com.hidden2",
            "com.example.b",
        )
        val movedVisible = listOf(app("com.example.b"), app("com.example.a"))
        assertEquals(
            listOf(
                "com.example.b",
                "com.example.a",
                "com.removed1",
                "com.hidden1",
                "com.removed2",
                "com.hidden2",
                "com.unorderedHidden",
            ),
            mergedOrderAfterReorder(previousOrder, movedVisible, installed),
        )

        assertEquals(
            listOf("com.example.b", "com.example.a", "com.removed1", "com.removed2"),
            mergedOrderAfterReorder(
                listOf("com.removed1", "com.example.a", "com.removed2", "com.example.b"),
                movedVisible,
                catalog("com.example.a", "com.example.b"),
            ),
        )

        val noPrevious = mergedOrderAfterReorder(
            emptyList(),
            listOf(app("com.example.b"), app("com.example.a")),
            installed,
        )
        assertEquals(
            listOf("com.example.b", "com.example.a", "com.hidden1", "com.hidden2", "com.unorderedHidden"),
            noPrevious,
        )
    }

    @Test
    fun orderedAppsKeepsConfiguredOrderAndStableUnknownOrder() {
        val apps = catalog("com.x", "com.y", "com.z", "com.w")
        assertEquals(
            listOf("com.z", "com.x", "com.y", "com.w"),
            orderedApps(apps, listOf("com.z", "com.x")).map { it.packageName },
        )
        assertEquals(apps, orderedApps(apps, emptyList()))
    }

    @Test
    fun focusRestorationFindsMovedOrSurvivingPackageAndFallsBackSafely() {
        val original = catalog("com.a", "com.b", "com.c")
        val moved = listOf(app("com.c"), app("com.a"), app("com.b"))
        assertEquals(2, reorderCancelFocus(original, moved, 0))
        assertEquals(0, reorderCancelFocus(original, moved, 1))
        assertEquals(1, reorderCancelFocus(original, moved, 2))
        assertEquals(0, reorderCancelFocus(original, moved, 99))

        assertEquals(1, preservedFocusIndex("com.b", original))
        assertEquals(0, preservedFocusIndex("com.removed", original))
        assertEquals(0, preservedFocusIndex(null, original))
        assertEquals(0, preservedFocusIndex("com.a", emptyList()))
    }

    @Test
    fun emptySelectionLongPressSingleFiresAndCancelClearsPendingPress() {
        val emptyHome = OkPressTarget(HomeInputMode.Home, Zone.Dock, 0, reordering = false)
        val (down, downDecision) = OkLongPressState().onOkDown(1_000L, 0, false, emptyHome)
        assertEquals(OkDownDecision.Schedule, downDecision)
        val fired = down.onOkTimer(down.serial, emptyHome)
        assertTrue(fired.fire)
        assertFalse(canStartReorder(Zone.Dock, appsCount = 0, reordering = false))
        assertFalse(fired.state.onOkTimer(down.serial, emptyHome).fire)
        val (released, upDecision) = fired.state.onOkUp(1_600L, emptyHome)
        assertEquals(OkUpDecision.Consume, upDecision)
        assertFalse(released.held)
        assertFalse(released.longFired)
        assertEquals(OkUpDecision.Consume, released.onOkUp(1_650L, emptyHome).second)

        val (pending, _) = OkLongPressState().onOkDown(2_000L, 0, false, emptyHome)
        val canceled = pending.cancelPending()
        assertFalse(canceled.onOkTimer(pending.serial, emptyHome).fire)
        assertEquals(OkUpDecision.Consume, canceled.onOkUp(2_600L, emptyHome).second)
        val (fresh, freshDecision) = canceled.onOkDown(3_000L, 0, false, emptyHome)
        assertEquals(OkDownDecision.Schedule, freshDecision)
        assertEquals(OkUpDecision.Activate(emptyHome), fresh.onOkUp(3_100L, emptyHome).second)
    }
}
