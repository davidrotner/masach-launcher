package io.github.davidrotner.masach.ui.personalwallpaper

import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.FakeBackend
import io.github.davidrotner.masach.data.personalwallpaper.FakeClock
import io.github.davidrotner.masach.data.personalwallpaper.FakeEncoder
import io.github.davidrotner.masach.data.personalwallpaper.FakeLifecycle
import io.github.davidrotner.masach.data.personalwallpaper.FakeTokens
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOrientation
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperStorage
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPixels
import io.github.davidrotner.masach.data.personalwallpaper.makePixels
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeBlockReason
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeLoadStatus
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeModal
import io.github.davidrotner.masach.ui.remotehome.RemoteHomePhase
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeUiInput
import io.github.davidrotner.masach.ui.remotehome.remoteHomeScreenshotCanShowUi
import io.github.davidrotner.masach.ui.remotehome.remoteHomeScreenshotCaptureSafe
import io.github.davidrotner.masach.ui.remotehome.remoteHomeScreenshotRequestSafe
import io.github.davidrotner.masach.ui.remotehome.resolveRemoteHomeState
import io.github.davidrotner.masach.model.AppEntry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class HomeFakePreferences : ProfilePreferences {
    val values = LinkedHashMap<String, Any?>()
    var failNextCommit = false

    override fun contains(key: String): Boolean = values.containsKey(key)

    override fun getString(key: String, defaultValue: String?): String? =
        when (val value = values[key]) {
            null -> defaultValue
            is String -> value
            else -> defaultValue
        }

    override fun getInt(key: String, defaultValue: Int): Int =
        when (val value = values[key]) {
            null -> defaultValue
            is Int -> value
            else -> defaultValue
        }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        when (val value = values[key]) {
            null -> defaultValue
            is Boolean -> value
            else -> defaultValue
        }

    override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
        when (val value = values[key]) {
            null -> defaultValue
            is Set<*> -> value.mapNotNull { it as? String }.toSet()
            else -> defaultValue
        }

    override fun edit(): ProfilePreferences.Editor = Editor()

    private inner class Editor : ProfilePreferences.Editor {
        private val updates = LinkedHashMap<String, String?>()

        override fun putString(key: String, value: String?): ProfilePreferences.Editor {
            updates[key] = value
            return this
        }

        override fun remove(key: String): ProfilePreferences.Editor {
            updates[key] = null
            return this
        }

        override fun commit(): Boolean {
            if (failNextCommit) {
                failNextCommit = false
                return false
            }
            for ((key, value) in updates) {
                if (value == null) values.remove(key) else values[key] = value
            }
            return true
        }

        override fun apply() {
            for ((key, value) in updates) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }
    }
}

private class FakeHomeImage(
    override val width: Int,
    override val height: Int,
) : PersonalWallpaperHomeImage {
    var recycles = 0
    var recycled = false

    override fun recycle() {
        recycles++
        recycled = true
    }
}

class PersonalWallpaperHomeIntegrationTest {
    private fun projectFile(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"))
        return candidates.firstOrNull { it.isFile } ?: error("missing $relative")
    }

    private fun fixtureEnv() = object {
        val prefs = HomeFakePreferences()
        val settings = Settings(prefs)
        val backend = FakeBackend()
        val clock = FakeClock()
        val lifecycle = FakeLifecycle()
        val tokens = FakeTokens()
        val encoder = FakeEncoder()
        val storage = PersonalWallpaperStorage(
            backend = backend,
            profilePort = settings.personalWallpaperProfilePort(),
            tokens = tokens,
        )
        val controller = PersonalWallpaperController(
            storage = storage,
            encoder = encoder,
            lifecycle = lifecycle,
            clock = clock,
            tokens = tokens,
        )
        val owner = PersonalWallpaperOwnerContext("living-room", "life-1", PersonalWallpaperRole.OWNER)

        fun save(seed: Int = 1) {
            val prepared = controller.preparePreview(
                owner,
                "image-$seed",
                makePixels(width = 2, height = 2, seed = seed),
                PersonalWallpaperOrientation.NORMAL,
            ) as PersonalWallpaperPreviewResult.Ready
            val confirmed = confirmLocalPhysicalWallpaper(
                controller = controller,
                preview = prepared.preview,
                owner = owner,
                confirmationId = "ok-$seed",
                occurredAtMonotonicMs = clock.now,
            ) as PersonalWallpaperConfirmationResult.Confirmed
            val saved = controller.saveConfirmed(owner, confirmed.confirmed)
            assertTrue("save failed: $saved", saved is PersonalWallpaperSaveResult.Saved)
        }
    }

    @Test
    fun loaderShowsPersonalWipesBytesAndFallsBackTruthfullyOnDecodeFailure() {
        val env = fixtureEnv()
        val bundled = "leaf"
        val noPersonal = PersonalWallpaperHomeLoader(env.controller) { record, bytes ->
            FakeHomeImage(record.width, record.height)
        }.load(bundled)
        assertEquals(PersonalWallpaperHomeUiState.Bundled(bundled), noPersonal)

        env.save()
        var capturedBytes: ByteArray? = null
        var decoded = 0
        val loader = PersonalWallpaperHomeLoader(env.controller) { record, bytes ->
            capturedBytes = bytes
            assertEquals(2, record.width)
            assertEquals(2, record.height)
            decoded++
            FakeHomeImage(record.width, record.height)
        }
        val personal = loader.load(bundled)
        assertTrue(personal is PersonalWallpaperHomeUiState.Personal)
        personal as PersonalWallpaperHomeUiState.Personal
        assertEquals(2, personal.width)
        assertEquals(1, decoded)
        assertTrue(capturedBytes!!.all { it == 0.toByte() })

        val replacement = FakeHomeImage(personal.width, personal.height)
        val next = replacePersonalWallpaperHomeState(
            personal,
            PersonalWallpaperHomeUiState.Personal("next", 2, 2, replacement),
        )
        assertEquals(1, (personal.image as FakeHomeImage).recycles)
        assertTrue(next is PersonalWallpaperHomeUiState.Personal)
        next.releaseHomeImage()
        assertEquals(1, replacement.recycles)

        val failing = PersonalWallpaperHomeLoader(env.controller) { _, _ -> null }.load(bundled)
        assertEquals(
            PersonalWallpaperHomeUiState.BundledFallback(
                bundled,
                PersonalWallpaperFailure.DECODE_FAILED,
            ),
            failing,
        )
        assertTrue(
            personalWallpaperFailureMessage(PersonalWallpaperFailure.DECODE_FAILED).contains("רקע"),
        )

        val wrongDims = PersonalWallpaperHomeLoader(env.controller) { _, _ ->
            FakeHomeImage(3, 3)
        }.load(bundled)
        assertEquals(
            PersonalWallpaperHomeUiState.BundledFallback(
                bundled,
                PersonalWallpaperFailure.DECODE_FAILED,
            ),
            wrongDims,
        )
    }

    @Test
    fun loaderReportsCorruptStorageFallbackUsingBundledId() {
        val env = fixtureEnv()
        env.save()
        val stateName = env.backend.list().first { it == "state.v1" }
        env.backend.files[stateName] = byteArrayOf(1, 2, 3, 4)
        val state = PersonalWallpaperHomeLoader(env.controller) { record, _ ->
            FakeHomeImage(record.width, record.height)
        }.load("city")
        assertTrue(state is PersonalWallpaperHomeUiState.BundledFallback)
        state as PersonalWallpaperHomeUiState.BundledFallback
        assertEquals("city", state.wallpaperId)
        assertEquals(PersonalWallpaperFailure.CORRUPT_STATE, state.failure)
    }

    @Test
    fun selectingBundledAgainAtomicallyClearsSelectionAndPreservesProfileSecretsRecent() {
        val env = fixtureEnv()
        env.prefs.values["pairing_private_key"] = "secret"
        env.settings.nickname = "דנה"
        env.settings.recent = listOf("com.example.one")
        env.save()
        assertNotNull(env.settings.personalWallpaperSelection)
        assertFalse(env.controller.discardUnselectedWallpaper())
        assertTrue(env.backend.files.keys.any { it.startsWith("wallpaper-") })

        assertTrue(selectBundledWallpaper(env.settings, "leaf", env.controller))
        assertNull(env.settings.personalWallpaperSelection)
        assertTrue(env.backend.files.keys.none { it.startsWith("wallpaper-") })
        assertEquals("leaf", env.settings.wallpaperId)
        assertEquals("דנה", env.settings.nickname)
        assertEquals(listOf("com.example.one"), env.settings.recent)
        assertEquals("secret", env.prefs.values["pairing_private_key"])
        val resolved = PersonalWallpaperHomeLoader(env.controller) { record, _ ->
            FakeHomeImage(record.width, record.height)
        }.load(env.settings.wallpaperId)
        assertEquals(PersonalWallpaperHomeUiState.Bundled("leaf"), resolved)

        env.save(seed = 2)
        val selectionBefore = env.settings.personalWallpaperSelection
        env.prefs.failNextCommit = true
        assertFalse(selectBundledWallpaper(env.settings, "city", env.controller))
        assertEquals(selectionBefore, env.settings.personalWallpaperSelection)
        assertEquals("leaf", env.settings.wallpaperId)
    }

    @Test
    fun lifecycleRotatesIdentityAndProvidesOwnerContext() {
        val lifecycle = HomePersonalWallpaperLifecycle(FakeTokens())
        val roomA = PersonalWallpaperHomeIdentity.roomId(paired = true, roomName = "סלון")
        val roomB = PersonalWallpaperHomeIdentity.roomId(paired = true, roomName = "חדר שינה")
        assertTrue(roomA != roomB)
        assertTrue(roomA.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")))
        assertTrue(PersonalWallpaperHomeIdentity.roomId(paired = false, roomName = "סלון") == "local-home")
        val first = lifecycle.transition(roomA, active = true)
        val firstOwner = lifecycle.activeOwnerContext()!!
        assertEquals(roomA, first.roomId)
        assertEquals(PersonalWallpaperRole.OWNER, firstOwner.role)
        val second = lifecycle.transition(roomA, active = false)
        assertTrue(first.lifecycleId != second.lifecycleId)
        assertNull(lifecycle.activeOwnerContext())
        val third = lifecycle.transition(roomA, active = true)
        assertTrue(second.lifecycleId != third.lifecycleId)
        assertTrue(first.lifecycleId != third.lifecycleId)
        val fourth = lifecycle.transition(roomB, active = true)
        assertTrue(third.lifecycleId != fourth.lifecycleId)
        assertEquals(roomB, lifecycle.current()!!.roomId)
    }

    @Test
    fun homeEligibilityGateBlocksScreenshotsForPreviewAndPrivateWallpaperWhileKeepingIdleHomeCommandable() {
        val active = RemoteHomeUiInput(
            lifecycleResumed = true,
            rootFocused = true,
            loadStatus = RemoteHomeLoadStatus.Loaded,
            visibleApps = listOf(
                AppEntry("com.example.synthetic.player", "com.example.synthetic.player.Main", "נגן", "generic"),
            ),
            roomName = "סלון",
        )
        val activeState = resolveRemoteHomeState(active)
        assertEquals(RemoteHomePhase.Active, activeState.phase)
        assertTrue(activeState.acceptingCommands)
        assertTrue(activeState.captureEligible)

        val preview = resolveRemoteHomeState(
            active.copy(
                modal = RemoteHomeModal.PersonalWallpaperPreview,
                personalWallpaperPreviewActive = true,
                privateWallpaperVisible = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, preview.phase)
        assertEquals(RemoteHomeBlockReason.PersonalWallpaperPreview, preview.reason)
        assertFalse(preview.acceptingCommands)
        assertFalse(preview.captureEligible)
        assertNull(preview.localField)
        preview.toHostState()

        val privateWallpaper = resolveRemoteHomeState(
            active.copy(privateWallpaperVisible = true),
        )
        assertEquals(RemoteHomePhase.Active, privateWallpaper.phase)
        assertNull(privateWallpaper.reason)
        assertTrue(privateWallpaper.acceptingCommands)
        assertEquals(ForegroundState.HOME, privateWallpaper.foreground)
        assertEquals(RemoteControlStatus.ACTIVE, privateWallpaper.remote)
        assertFalse(privateWallpaper.captureEligible)
        assertEquals(
            setOf("com.example.synthetic.player"),
            privateWallpaper.approvedPackages,
        )
        val privateHost = privateWallpaper.toHostState()
        assertEquals(ForegroundState.HOME, privateHost.foreground)
        assertEquals(RemoteControlStatus.ACTIVE, privateHost.remote)

        val loadingPrivate = resolveRemoteHomeState(
            active.copy(loadStatus = RemoteHomeLoadStatus.Loading, privateWallpaperVisible = true),
        )
        assertEquals(RemoteHomePhase.Paused, loadingPrivate.phase)
        assertEquals(RemoteHomeBlockReason.Loading, loadingPrivate.reason)
        assertFalse(loadingPrivate.captureEligible)

        val transitionPrivate = resolveRemoteHomeState(
            active.copy(privateWallpaperVisible = true, transition = true),
        )
        assertEquals(RemoteHomePhase.Paused, transitionPrivate.phase)
        assertEquals(RemoteHomeBlockReason.Transition, transitionPrivate.reason)
        assertFalse(transitionPrivate.captureEligible)

        val editorActive = resolveRemoteHomeState(
            active.copy(
                modal = RemoteHomeModal.ProfileEditor,
                privateWallpaperVisible = true,
                profileFieldFocus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic"),
            ),
        )
        assertEquals(RemoteHomePhase.Active, editorActive.phase)
        assertTrue(editorActive.acceptingCommands)
        assertNotNull(editorActive.localField)
        assertFalse(editorActive.captureEligible)

        val approvalBundled = resolveRemoteHomeState(active.copy(screenshotApprovalActive = true))
        assertEquals(RemoteHomePhase.Modal, approvalBundled.phase)
        assertEquals(RemoteHomeBlockReason.ScreenshotApproval, approvalBundled.reason)
        assertTrue(approvalBundled.captureEligible)

        val approvalPrivate = resolveRemoteHomeState(
            active.copy(screenshotApprovalActive = true, privateWallpaperVisible = true),
        )
        assertEquals(RemoteHomePhase.Modal, approvalPrivate.phase)
        assertEquals(RemoteHomeBlockReason.ScreenshotApproval, approvalPrivate.reason)
        assertFalse(approvalPrivate.captureEligible)

        assertTrue(remoteHomeScreenshotRequestSafe(activeState, windowReady = true, sensitiveOverlay = false))
        assertTrue(remoteHomeScreenshotCaptureSafe(activeState, windowReady = true, sensitiveOverlay = false))
        assertTrue(remoteHomeScreenshotCanShowUi(activeState, activityAttached = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotRequestSafe(privateWallpaper, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(privateWallpaper, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCanShowUi(privateWallpaper, activityAttached = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(loadingPrivate, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(transitionPrivate, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotRequestSafe(preview, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(preview, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(approvalPrivate, windowReady = true, sensitiveOverlay = false))
        assertTrue(remoteHomeScreenshotCaptureSafe(approvalBundled, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(activeState, windowReady = true, sensitiveOverlay = true))
    }

    @Test
    fun homeWiringUsesOneSharedControllerIoResolutionBackupConfigAndM1PhysicalFlow() {
        val home = projectFile("src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt").readText()
        assertTrue(home.contains("AndroidPersonalWallpaper.controller("))
        assertEquals(1, Regex("AndroidPersonalWallpaper\\.controller\\(").findAll(home).count())
        assertTrue(home.contains("profilePort = settings.personalWallpaperProfilePort()"))
        assertTrue(home.contains("lifecycle = personalLifecycle"))
        assertTrue(home.contains("personalRecoveryStarted.compareAndSet(false, true)"))
        assertTrue(home.contains("personalController.recover()"))
        assertTrue(home.contains("personalHomeLoader.load(bundledId)"))
        assertTrue(home.contains("withContext(Dispatchers.IO)"))
        assertTrue(home.contains("PersonalWallpaperHomeUiState.BundledFallback"))
        assertTrue(home.contains("PersonalWallpaperFailureBanner"))
        assertTrue(home.contains("personalWallpaperConfig = personalBackupConfig"))
        assertTrue(home.contains("PersonalWallpaperBackupConfig("))
        assertTrue(home.contains("AndroidBoundedWallpaperDecoder()"))
        assertTrue(home.contains("AndroidElapsedRealtimeClock"))
        assertTrue(home.contains("personalReloadTick++"))
        assertTrue(home.contains("selectBundledWallpaper(settings, wallpaper.id, personalController)"))
        assertTrue(home.contains("PersonalWallpaperM1PreviewOverlay("))
        assertTrue(home.contains("PersonalWallpaperM1PreparingOverlay("))
        assertTrue(home.contains("PersonalWallpaperOwnerActionHint("))
        assertTrue(home.contains("handlePersonalWallpaperM1Key("))
        assertTrue(home.contains("confirmLocalPhysicalWallpaper("))
        assertTrue(home.contains("PersonalWallpaperM1Source.fromState(transferState)"))
        assertTrue(home.contains("!modal.source.matches(latestTransfer)"))
        assertTrue(home.contains("personalLifecycle.activeOwnerContext() != modal.owner"))
        assertTrue(home.contains("personalController.onLifecycleChanged()"))
        assertTrue(home.contains("personalController.cancelPreview("))
        assertFalse(home.contains("PhysicalOwnerConfirmation("))
        assertFalse(home.contains("NETWORK_COMMAND"))
        assertFalse(home.contains("AUTOMATED"))

        val state = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/RemoteHomeState.kt",
        ).readText()
        assertTrue(state.contains("PersonalWallpaperPreview"))
        assertTrue(state.contains("captureEligible"))
        assertFalse(state.contains("PrivateWallpaper"))
        assertTrue(state.contains("personalWallpaperPreviewActive"))
        assertTrue(state.contains("privateWallpaperVisible"))

        val homeBuild = home
            .substringAfter("fun buildRemoteHomeState()")
            .substringBefore("fun ensureRemoteHomeActive()")
        assertTrue(homeBuild.contains("personalHomeWallpaper is PersonalWallpaperHomeUiState.Personal"))
        assertTrue(homeBuild.contains("personalHomeWallpaper is PersonalWallpaperHomeUiState.Loading"))
        assertTrue(homeBuild.contains("privateWallpaperVisible = privateWallpaperVisible"))
        assertFalse(homeBuild.contains("!privateWallpaperVisible"))

        val runtime = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidRemoteRuntime.kt",
        ).readText()
        assertTrue(runtime.contains("if (previous.captureEligible && !state.captureEligible)"))
        assertTrue(runtime.contains("remoteHomeScreenshotCaptureSafe("))
        assertTrue(runtime.contains("remoteHomeScreenshotCanShowUi("))
        assertTrue(runtime.contains("remoteHomeScreenshotRequestSafe("))
        assertTrue(state.contains("internal fun remoteHomeScreenshotCaptureSafe("))
        assertTrue(state.contains("internal fun remoteHomeScreenshotCanShowUi("))
        assertTrue(state.contains("internal fun remoteHomeScreenshotRequestSafe("))
    }
}
