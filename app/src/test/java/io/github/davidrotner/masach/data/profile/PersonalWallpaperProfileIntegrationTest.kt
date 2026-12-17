package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PersonalWallpaperProfileIntegrationTest {
    private class FakePreferences : ProfilePreferences {
        val values = LinkedHashMap<String, Any?>()
        var commitAttempts = 0
        var applyCount = 0
        var failNextCommit = false
        var mutateBeforeFailure = false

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

        fun snapshot(): Map<String, Any?> = values.mapValues { (_, value) ->
            if (value is Set<*>) value.toSet() else value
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

            private fun applyOps() {
                for ((key, value) in updates) {
                    if (value == null) values.remove(key) else values[key] = value
                }
            }

            override fun commit(): Boolean {
                commitAttempts++
                val shouldFail = failNextCommit
                if (shouldFail) failNextCommit = false
                if (shouldFail) {
                    if (mutateBeforeFailure) applyOps()
                    return false
                }
                applyOps()
                return true
            }

            override fun apply() {
                applyCount++
                applyOps()
            }
        }
    }

    private fun selection(idChar: String, shaChar: String): PersonalWallpaperSelection =
        PersonalWallpaperSelection(
            id = idChar.repeat(32),
            sha256 = shaChar.repeat(64),
        )

    private fun remoteSnapshot() = ProfileSnapshot(
        wallpaperId = "city",
        motionEnabled = true,
        selectionMode = SelectionMode.SELECTED,
        selectedPackages = setOf("com.example.present"),
        order = listOf("com.example.present", "com.example.removed"),
        nickname = "דנה",
        hiddenPackages = emptySet(),
        roomName = "סלון",
    )

    @Test
    fun legacyProfileWithoutSelectionDecodesAndRealPortCasIsDurableAndSideEffectFree() {
        val prefs = FakePreferences().apply {
            values["pairing_private_key"] = "secret"
        }
        val legacySnapshot = ProfileSnapshot(wallpaperId = "leaf", nickname = "דנה")
        val legacyJson = ProfileCodec.encodeLocal(
            StoredProfile(legacySnapshot, listOf("com.example.recent"))
        ).replace(",\"personalWallpaperSelection\":null", "")
        prefs.values[ProfileStore.KEY_PROFILE] = legacyJson

        val settings = Settings(prefs)
        assertNull(settings.personalWallpaperSelection)
        val port = settings.personalWallpaperProfilePort()
        assertNull(port.readCommittedSelection())
        assertEquals(0, prefs.commitAttempts)
        assertEquals(legacyJson, prefs.values[ProfileStore.KEY_PROFILE])

        val first = selection("a", "b")
        assertTrue(port.commitWallpaperSelection("1".repeat(32), null, first))
        assertEquals(1, prefs.commitAttempts)
        assertEquals(first, port.readCommittedSelection())
        assertEquals(1, prefs.commitAttempts)
        assertEquals(legacySnapshot, Settings(prefs).profileSnapshot())
        assertEquals(listOf("com.example.recent"), Settings(prefs).recent)
        assertEquals("secret", prefs.values["pairing_private_key"])

        val before = prefs.snapshot()
        assertFalse(port.commitWallpaperSelection("2".repeat(32), null, selection("c", "d")))
        assertFalse(port.commitWallpaperSelection("bad", first, selection("c", "d")))
        assertEquals(before, prefs.snapshot())
        assertEquals(1, prefs.commitAttempts)

        val second = selection("c", "d")
        assertTrue(port.commitWallpaperSelection("3".repeat(32), first, second))
        assertEquals(second, Settings(prefs).personalWallpaperSelection)
        val restarted = Settings(FakePreferences().apply { values.putAll(prefs.values) })
        assertEquals(second, restarted.personalWallpaperSelection)
    }

    @Test
    fun selectionCommitPreservesRemoteReceiptAndRemoteCommitPreservesPrivateSelection() {
        val prefs = FakePreferences().apply {
            values["pairing_private_key"] = "secret"
            values["approval_id"] = "approval-123"
        }
        val settings = Settings(prefs)
        val remote = remoteSnapshot()
        val receiptTime = Instant.parse("2026-12-16T12:00:00Z")
        val applied = settings.applyRemoteProfile(
            expectedRevision = 0L,
            snapshot = remote,
            requestId = "prof_remote_1",
            operationFingerprint = "fingerprint-1",
            completedAt = receiptTime,
        )
        assertTrue(applied is RemoteProfileApplyResult.Applied)
        val receiptBefore = settings.remoteAppliedReceipt()
        assertEquals(1L, settings.remoteProfileState().revision)

        val first = selection("a", "b")
        assertTrue(
            settings.personalWallpaperProfilePort()
                .commitWallpaperSelection("1".repeat(32), null, first)
        )
        assertEquals(1L, settings.remoteProfileState().revision)
        assertEquals(remote, settings.remoteProfileState().remoteBaseline)
        assertEquals(receiptBefore, settings.remoteAppliedReceipt())
        assertEquals("secret", prefs.values["pairing_private_key"])
        assertEquals("approval-123", prefs.values["approval_id"])

        // Remote edit/copy maps only editable profile fields; private selection is
        // neither exposed in the snapshot nor cleared by applying the remote commit.
        val remoteSecond = remote.copy(nickname = "נועה", wallpaperId = "leaf", order = listOf("com.example.present"))
        val secondApply = settings.applyRemoteProfile(
            expectedRevision = 1L,
            snapshot = remoteSecond,
            requestId = "prof_remote_2",
            operationFingerprint = "fingerprint-2",
            completedAt = receiptTime.plusSeconds(1),
        )
        assertTrue(secondApply is RemoteProfileApplyResult.Applied)
        assertEquals(first, settings.personalWallpaperSelection)
        assertEquals(remoteSecond, settings.profileSnapshot())
        assertFalse(settings.profileSnapshot().toString().contains("a".repeat(32)))
        assertEquals(2L, settings.remoteProfileState().revision)
        assertEquals("prof_remote_2", settings.remoteAppliedReceipt()?.requestId)
        assertEquals("secret", prefs.values["pairing_private_key"])

        // Local private selection changes do not clear the durable 2.1 receipt.
        val next = selection("c", "d")
        assertTrue(
            settings.personalWallpaperProfilePort()
                .commitWallpaperSelection("2".repeat(32), first, next)
        )
        assertEquals("prof_remote_2", settings.remoteAppliedReceipt()?.requestId)
        assertEquals(2L, settings.remoteProfileState().revision)
        assertEquals(next, settings.personalWallpaperSelection)
    }

    @Test
    fun combinedProfileAndSelectionCommitIsAtomicCasAndPreservesReceipt() {
        val prefs = FakePreferences().apply {
            values["pairing_private_key"] = "secret"
        }
        val settings = Settings(prefs)
        val baseline = ProfileSnapshot(wallpaperId = "mountains", nickname = "דנה")
        val receiptTime = Instant.parse("2026-12-16T12:00:00Z")
        assertTrue(
            settings.applyRemoteProfile(
                expectedRevision = 0L,
                snapshot = baseline,
                requestId = "prof_atomic_1",
                operationFingerprint = "fp-1",
                completedAt = receiptTime,
            ) is RemoteProfileApplyResult.Applied
        )
        settings.recent = listOf("com.example.recent")
        val oldSelection = selection("a", "b")
        assertTrue(
            settings.personalWallpaperProfilePort()
                .commitWallpaperSelection("1".repeat(32), null, oldSelection)
        )
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts

        val target = ProfileSnapshot(
            wallpaperId = "city",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.example.present"),
            order = listOf("com.example.present"),
            nickname = "נועה",
        )
        val newSelection = selection("c", "d")
        assertEquals(
            PersonalWallpaperProfileCommitResult.Stale(baseline, oldSelection),
            settings.commitProfileAndPersonalWallpaperSelectionIfUnchanged(
                expectedBaseline = baseline.copy(nickname = "אחר"),
                snapshot = target,
                expectedSelection = oldSelection,
                nextSelection = newSelection,
            ),
        )
        assertEquals(
            PersonalWallpaperProfileCommitResult.Stale(baseline, oldSelection),
            settings.commitProfileAndPersonalWallpaperSelectionIfUnchanged(
                expectedBaseline = baseline,
                snapshot = target,
                expectedSelection = null,
                nextSelection = newSelection,
            ),
        )
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)

        assertEquals(
            PersonalWallpaperProfileCommitResult.Success,
            settings.commitProfileAndPersonalWallpaperSelectionIfUnchanged(
                expectedBaseline = baseline,
                snapshot = target,
                expectedSelection = oldSelection,
                nextSelection = newSelection,
            ),
        )
        assertEquals(commitsBefore + 1, prefs.commitAttempts)
        assertEquals(target, settings.profileSnapshot())
        assertEquals(newSelection, settings.personalWallpaperSelection)
        assertEquals(listOf("com.example.recent"), settings.recent)
        assertEquals("secret", prefs.values["pairing_private_key"])
        assertEquals(1L, settings.remoteProfileState().revision)
        assertEquals("prof_atomic_1", settings.remoteAppliedReceipt()?.requestId)

        // Failed durable commit rolls back both snapshot and selection.
        val afterSuccess = prefs.snapshot()
        val nextTarget = target.copy(nickname = "אחר")
        val nextSelection = selection("e", "f")
        prefs.failNextCommit = true
        prefs.mutateBeforeFailure = true
        assertEquals(
            PersonalWallpaperProfileCommitResult.StorageFailure,
            settings.commitProfileAndPersonalWallpaperSelectionIfUnchanged(
                expectedBaseline = target,
                snapshot = nextTarget,
                expectedSelection = newSelection,
                nextSelection = nextSelection,
            ),
        )
        assertEquals(afterSuccess, prefs.snapshot())
        assertEquals(target, settings.profileSnapshot())
        assertEquals(newSelection, settings.personalWallpaperSelection)
    }

    @Test
    fun corruptProfileFailsPortRecoveryClosedAndNeverExposesSelection() {
        val prefs = FakePreferences().apply {
            values[ProfileStore.KEY_PROFILE] = "{not-json"
            values["pairing_private_key"] = "secret"
        }
        val settings = Settings(prefs)
        assertNull(settings.personalWallpaperSelection)
        try {
            settings.personalWallpaperProfilePort().readCommittedSelection()
            fail("expected corrupt profile to fail closed")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals("{not-json", prefs.values[ProfileStore.KEY_PROFILE])
        assertEquals(0, prefs.commitAttempts)
        assertEquals("secret", prefs.values["pairing_private_key"])
    }
}
