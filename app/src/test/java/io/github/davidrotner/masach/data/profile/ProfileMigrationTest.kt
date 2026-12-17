package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.ui.homeApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileMigrationTest {

    private class FakePreferences : ProfilePreferences {
        val values = LinkedHashMap<String, Any>()
        var commitAttempts = 0
        var applyCount = 0
        var failNextCommit = false
        var mutateBeforeFailure = false

        fun seedString(key: String, value: String) {
            values[key] = value
        }

        fun seedInt(key: String, value: Int) {
            values[key] = value
        }

        fun seedBoolean(key: String, value: Boolean) {
            values[key] = value
        }

        fun seedStringSet(key: String, value: Set<String>) {
            values[key] = value.toSet()
        }

        fun snapshot(): Map<String, Any> = values.mapValues { (_, value) ->
            if (value is Set<*>) value.toSet() else value
        }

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

        override fun edit(): ProfilePreferences.Editor = FakeEditor()

        private inner class FakeEditor : ProfilePreferences.Editor {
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

    private fun catalog(vararg packages: String): List<AppEntry> =
        packages.map { pkg ->
            AppEntry(
                packageName = pkg,
                activityName = "$pkg.MainActivity",
                label = pkg.substringAfterLast('.'),
                glyph = "generic",
            )
        }

    @Test
    fun freshInstallDefaultsMigrateToVersionedProfile() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)

        assertEquals(Wallpapers.DEFAULT_INDEX, settings.wallpaperIndex)
        assertEquals("mountains", settings.wallpaperId)
        assertFalse(settings.motionEnabled)
        assertNull(settings.visiblePackages)
        assertEquals(emptyList<String>(), settings.order)
        assertEquals(emptyList<String>(), settings.recent)
        assertEquals("", settings.nickname)

        val snapshot = settings.profileSnapshot()
        assertEquals(ProfileSchema.CURRENT_VERSION, snapshot.schemaVersion)
        assertEquals("mountains", snapshot.wallpaperId)
        assertEquals(SelectionMode.ALL, snapshot.selectionMode)
        assertEquals(emptySet<String>(), snapshot.selectedPackages)
        assertEquals(emptyList<String>(), snapshot.order)

        val raw = prefs.values[ProfileStore.KEY_PROFILE] as String
        assertTrue(raw.contains("\"schema\":1"))
        assertTrue(raw.contains("\"wallpaperId\":\"mountains\""))
        assertTrue(raw.contains("\"selectionMode\":\"all\""))
    }

    @Test
    fun wallpaperIndicesMapToOriginalStableIds() {
        val ids = listOf("horizon", "leaf", "mountains", "city", "jellyfish")
        assertEquals(ids, Wallpapers.all.map { it.id })

        ids.forEachIndexed { index, id ->
            val prefs = FakePreferences().apply { seedInt("wallpaper_index", index) }
            val settings = Settings(prefs)
            assertEquals(index, settings.wallpaperIndex)
            assertEquals(id, settings.wallpaperId)
            assertEquals(id, settings.profileSnapshot().wallpaperId)
        }

        val low = FakePreferences().apply { seedInt("wallpaper_index", -5) }
        val high = FakePreferences().apply { seedInt("wallpaper_index", 99) }
        assertEquals(0, Settings(low).wallpaperIndex)
        assertEquals("horizon", Settings(low).wallpaperId)
        assertEquals(Wallpapers.all.lastIndex, Settings(high).wallpaperIndex)
        assertEquals("jellyfish", Settings(high).wallpaperId)
    }

    @Test
    fun migrationPreservesAllLegacyValuesAndIsIdempotent() {
        val prefs = FakePreferences().apply {
            seedInt("wallpaper_index", 4)
            seedBoolean("motion_enabled", true)
            seedStringSet("visible_packages", setOf("com.example.a", "com.removed"))
            seedString("order", "com.removed,com.example.b,com.example.a")
            seedString("recent", "com.example.a,com.example.b")
            seedString("profile_nickname", "  דנה\u0000  ")
        }
        val legacyBefore = prefs.snapshot()
        val settings = Settings(prefs)

        assertEquals(4, settings.wallpaperIndex)
        assertEquals("jellyfish", settings.wallpaperId)
        assertTrue(settings.motionEnabled)
        assertEquals(setOf("com.example.a", "com.removed"), settings.visiblePackages)
        assertEquals(
            listOf("com.removed", "com.example.b", "com.example.a"),
            settings.order,
        )
        assertEquals(listOf("com.example.a", "com.example.b"), settings.recent)
        assertEquals("דנה", settings.nickname)

        val snapshot = settings.profileSnapshot()
        assertEquals(ProfileSchema.CURRENT_VERSION, snapshot.schemaVersion)
        assertEquals("jellyfish", snapshot.wallpaperId)
        assertTrue(snapshot.motionEnabled)
        assertEquals(SelectionMode.SELECTED, snapshot.selectionMode)
        assertEquals(setOf("com.example.a", "com.removed"), snapshot.selectedPackages)
        assertEquals(
            listOf("com.removed", "com.example.b", "com.example.a"),
            snapshot.order,
        )
        assertEquals("דנה", snapshot.nickname)

        // Legacy keys are kept for rollback; the versioned profile remains authoritative.
        for ((key, value) in legacyBefore) {
            assertEquals(value, prefs.values[key])
        }
        val migratedRaw = prefs.values[ProfileStore.KEY_PROFILE] as String
        val commitsAfterMigration = prefs.commitAttempts
        prefs.seedInt("wallpaper_index", 0)
        prefs.seedString("profile_nickname", "אחר")
        val second = Settings(prefs)
        assertEquals("jellyfish", second.wallpaperId)
        assertEquals("דנה", second.nickname)
        assertEquals(migratedRaw, prefs.values[ProfileStore.KEY_PROFILE])
        assertEquals(commitsAfterMigration, prefs.commitAttempts)
    }

    @Test
    fun missingSelectionMeansAllButEmptySelectedNeverRevealsAll() {
        val allSettings = Settings(FakePreferences())
        assertNull(allSettings.visiblePackages)
        assertEquals(SelectionMode.ALL, allSettings.profileSnapshot().selectionMode)
        val apps = catalog("com.example.a", "com.example.new")
        assertEquals(apps, homeApps(apps, allSettings.visiblePackages))

        val emptySelectionPrefs = FakePreferences().apply {
            seedStringSet("visible_packages", emptySet())
            seedString("order", "com.removed")
        }
        val selected = Settings(emptySelectionPrefs)
        assertEquals(emptySet<String>(), selected.visiblePackages)
        assertEquals(SelectionMode.SELECTED, selected.profileSnapshot().selectionMode)
        assertTrue(selected.profileSnapshot().selectedPackages.isEmpty())
        assertTrue(homeApps(apps, selected.visiblePackages).isEmpty())
        assertEquals(listOf("com.removed"), selected.order)

        // Removing the last visible entry stays explicit selected-empty.
        selected.visiblePackages = setOf("com.example.a")
        selected.visiblePackages = emptySet()
        assertEquals(emptySet<String>(), selected.visiblePackages)
        assertEquals(SelectionMode.SELECTED, selected.profileSnapshot().selectionMode)
        assertTrue(homeApps(apps, selected.visiblePackages).isEmpty())
        assertEquals(listOf("com.removed"), selected.order)
        assertNull(Settings(FakePreferences()).profileSnapshot().selectedPackages.firstOrNull())
    }

    @Test
    fun selectedModeHidesNewAppsAndRetainsRemovedAndOrderEntries() {
        val prefs = FakePreferences().apply {
            seedStringSet("visible_packages", setOf("com.example.a", "com.removed"))
            seedString("order", "com.removed,com.example.a,com.hidden")
        }
        val settings = Settings(prefs)
        val apps = catalog("com.example.a", "com.example.new", "com.hidden")

        assertEquals(
            listOf("com.example.a"),
            homeApps(apps, settings.visiblePackages).map { it.packageName },
        )
        assertEquals(setOf("com.example.a", "com.removed"), settings.visiblePackages)
        assertEquals(
            listOf("com.removed", "com.example.a", "com.hidden"),
            settings.order,
        )

        settings.visiblePackages = setOf("com.example.a")
        assertEquals(
            listOf("com.removed", "com.example.a", "com.hidden"),
            settings.order,
        )

        settings.order = listOf("com.example.new", "com.example.a", "com.removed", "com.hidden")
        assertEquals(
            listOf("com.example.new", "com.example.a", "com.removed", "com.hidden"),
            settings.order,
        )
        assertEquals(setOf("com.example.a"), settings.visiblePackages)
        assertFalse(
            homeApps(apps, settings.visiblePackages).any { it.packageName == "com.example.new" }
        )
        assertEquals("com.removed", settings.profileSnapshot().order[2])
    }

    @Test
    fun existingCallersKeepBehaviorAndJsonRoundTripsNickname() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)

        settings.wallpaperIndex = 0
        assertEquals("horizon", settings.wallpaperId)
        settings.wallpaperIndex = 99
        assertEquals("jellyfish", settings.wallpaperId)
        settings.wallpaperIndex = -4
        assertEquals("horizon", settings.wallpaperId)
        settings.wallpaperId = "leaf"
        assertEquals(1, settings.wallpaperIndex)

        settings.motionEnabled = true
        assertTrue(settings.motionEnabled)
        settings.motionEnabled = false
        assertFalse(settings.motionEnabled)

        settings.visiblePackages = setOf("com.example.a")
        assertEquals(SelectionMode.SELECTED, settings.profileSnapshot().selectionMode)
        settings.visiblePackages = null
        assertEquals(SelectionMode.ALL, settings.profileSnapshot().selectionMode)
        assertTrue(settings.profileSnapshot().selectedPackages.isEmpty())

        settings.order = listOf("com.example.a", "com.removed")
        assertEquals(listOf("com.example.a", "com.removed"), settings.order)

        val recent = (1..25).map { "com.example.app$it" }
        settings.recent = recent
        assertEquals(recent.take(20), settings.recent)

        val trickyNickname = "דנה \"A\" \\ B"
        settings.nickname = "  $trickyNickname\u0000  "
        assertEquals(trickyNickname, settings.nickname)

        val reloaded = Settings(prefs)
        assertEquals(1, reloaded.wallpaperIndex)
        assertEquals("leaf", reloaded.wallpaperId)
        assertFalse(reloaded.motionEnabled)
        assertNull(reloaded.visiblePackages)
        assertEquals(listOf("com.example.a", "com.removed"), reloaded.order)
        assertEquals(recent.take(20), reloaded.recent)
        assertEquals(trickyNickname, reloaded.nickname)
        // The written profile is readable as strict JSON and has no legacy index.
        assertTrue(prefs.values[ProfileStore.KEY_PROFILE] is String)
        assertFalse((prefs.values[ProfileStore.KEY_PROFILE] as String).contains("wallpaper_index"))
    }

    @Test
    fun exportSnapshotExcludesRecentAndSecretsAndImportPreservesThem() {
        val prefs = FakePreferences().apply {
            seedString("pairing_private_key", "secret-key-material")
            seedString("approval_id", "approval-123")
            seedString("network_host", "192.0.2.1")
            seedString("recent", "com.unique.recent")
        }
        val initialKeys = prefs.values.keys.toSet()
        val settings = Settings(prefs)
        val snapshot = ProfileSnapshot(
            schemaVersion = ProfileSchema.CURRENT_VERSION,
            wallpaperId = "city",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.example.a", "com.removed.app"),
            order = listOf("com.removed.app", "com.example.a", "com.hidden.app"),
            nickname = "דנה",
        )

        assertEquals(ProfileImportResult.Success, settings.importProfile(snapshot))
        assertEquals(snapshot, settings.profileSnapshot())
        assertEquals(listOf("com.unique.recent"), settings.recent)
        assertEquals(initialKeys + ProfileStore.KEY_PROFILE, prefs.values.keys.toSet())
        assertEquals("secret-key-material", prefs.values["pairing_private_key"])
        assertEquals("approval-123", prefs.values["approval_id"])
        assertEquals("192.0.2.1", prefs.values["network_host"])
        assertEquals("com.unique.recent", prefs.values["recent"])

        val exported = settings.profileSnapshot()
        assertFalse(exported.toString().contains("com.unique.recent"))
        assertFalse(exported.toString().contains("secret-key-material"))
        assertFalse(exported.toString().contains("approval-123"))
        assertFalse(exported.toString().contains("192.0.2.1"))

        settings.recent = listOf("com.new.recent")
        val next = snapshot.copy(wallpaperId = "leaf", nickname = "נועה")
        assertEquals(ProfileImportResult.Success, settings.importProfile(next))
        assertEquals(listOf("com.new.recent"), settings.recent)
        assertEquals("secret-key-material", prefs.values["pairing_private_key"])
        assertEquals("approval-123", prefs.values["approval_id"])
        assertEquals("192.0.2.1", prefs.values["network_host"])
        assertEquals(next, settings.profileSnapshot())
    }

    @Test
    fun invalidImportIsRejectedWithoutAnyWrite() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val valid = ProfileSnapshot(
            wallpaperId = "leaf",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.example.a"),
            order = listOf("com.example.a", "com.removed"),
            nickname = "דנה",
        )
        assertEquals(ProfileImportResult.Success, settings.importProfile(valid))
        settings.recent = listOf("com.example.recent")
        prefs.seedString("pairing_private_key", "secret")
        val before = prefs.snapshot()
        val attemptsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount

        val cases = listOf(
            valid.copy(schemaVersion = 99) to ProfileValidationError.UnsupportedSchemaVersion,
            valid.copy(wallpaperId = "missing") to ProfileValidationError.UnknownWallpaper("missing"),
            valid.copy(
                selectionMode = SelectionMode.ALL,
                selectedPackages = setOf("com.example.a"),
            ) to ProfileValidationError.SelectedPackagesInAllMode,
            valid.copy(selectedPackages = setOf("bad package")) to
                ProfileValidationError.InvalidPackageId(
                    ProfileValidationError.PackageField.SELECTED,
                    "bad package",
                ),
            valid.copy(order = listOf("com.example.a", "bad/package")) to
                ProfileValidationError.InvalidPackageId(
                    ProfileValidationError.PackageField.ORDER,
                    "bad/package",
                ),
            valid.copy(order = listOf("com.example.a", "com.example.a")) to
                ProfileValidationError.DuplicateOrderEntry("com.example.a"),
            valid.copy(nickname = " דנה ") to ProfileValidationError.InvalidNickname(" דנה "),
            valid.copy(nickname = "א".repeat(33)) to
                ProfileValidationError.InvalidNickname("א".repeat(33)),
        )

        for ((invalid, expectedError) in cases) {
            val result = settings.importProfile(invalid)
            assertTrue(result is ProfileImportResult.Rejected)
            val errors = (result as ProfileImportResult.Rejected).errors
            assertTrue("Missing $expectedError in $errors", errors.contains(expectedError))
            assertEquals(valid, settings.profileSnapshot())
            assertEquals(listOf("com.example.recent"), settings.recent)
            assertEquals(before, prefs.snapshot())
            assertEquals(attemptsBefore, prefs.commitAttempts)
            assertEquals(appliesBefore, prefs.applyCount)
        }
    }

    @Test
    fun successfulImportReplacesProfileWithoutTouchingHistoryOrSecrets() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val old = ProfileSnapshot(
            wallpaperId = "leaf",
            motionEnabled = false,
            selectionMode = SelectionMode.ALL,
            order = listOf("com.example.old"),
            nickname = "דנה",
        )
        assertEquals(ProfileImportResult.Success, settings.importProfile(old))
        settings.recent = listOf("com.example.recent")
        prefs.seedString("pairing_private_key", "secret")
        val before = prefs.snapshot()

        val replacement = ProfileSnapshot(
            wallpaperId = "city",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = emptySet(),
            order = listOf("com.removed", "com.example.a"),
            nickname = "נועה",
        )
        assertEquals(ProfileImportResult.Success, settings.importProfile(replacement))
        assertEquals(replacement, settings.profileSnapshot())
        assertEquals(listOf("com.example.recent"), settings.recent)
        assertEquals("secret", prefs.values["pairing_private_key"])
        assertEquals(before.keys, prefs.values.keys)
        assertTrue(before[ProfileStore.KEY_PROFILE] != prefs.values[ProfileStore.KEY_PROFILE])
    }

    @Test
    fun failedImportCommitRollsBackToPreviousState() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val old = ProfileSnapshot(
            wallpaperId = "leaf",
            motionEnabled = false,
            selectionMode = SelectionMode.ALL,
            order = listOf("com.example.a"),
            nickname = "דנה",
        )
        val replacement = ProfileSnapshot(
            wallpaperId = "city",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.example.b"),
            order = listOf("com.example.b"),
            nickname = "נועה",
        )
        assertEquals(ProfileImportResult.Success, settings.importProfile(old))
        settings.recent = listOf("com.example.recent")
        prefs.seedString("pairing_private_key", "secret")
        val before = prefs.snapshot()

        prefs.failNextCommit = true
        prefs.mutateBeforeFailure = true
        val result = settings.importProfile(replacement)

        assertEquals(ProfileImportResult.StorageFailure, result)
        assertEquals(old, settings.profileSnapshot())
        assertEquals(listOf("com.example.recent"), settings.recent)
        assertEquals("secret", prefs.values["pairing_private_key"])
        assertEquals(before, prefs.snapshot())
    }

    @Test
    fun migrationCommitFailureKeepsLegacyStateAndRetries() {
        val prefs = FakePreferences().apply {
            seedInt("wallpaper_index", 3)
            seedString("profile_nickname", "דנה")
        }
        prefs.failNextCommit = true
        prefs.mutateBeforeFailure = true
        val first = Settings(prefs)

        assertEquals(3, first.wallpaperIndex)
        assertNull(prefs.values[ProfileStore.KEY_PROFILE])
        assertEquals(3, prefs.values["wallpaper_index"])
        assertEquals("דנה", prefs.values["profile_nickname"])

        val retry = Settings(prefs)
        assertEquals("city", retry.wallpaperId)
        assertNotNull(prefs.values[ProfileStore.KEY_PROFILE])
        assertEquals("דנה", Settings(prefs).nickname)
    }

    @Test
    fun malformedStoredProfileFallsBackToLegacyWithoutOverwriting() {
        val prefs = FakePreferences().apply {
            seedString(ProfileStore.KEY_PROFILE, "{not-json")
            seedInt("wallpaper_index", 1)
            seedString("profile_nickname", "דנה")
        }
        val settings = Settings(prefs)

        assertEquals("leaf", settings.wallpaperId)
        assertEquals("דנה", settings.nickname)
        assertEquals("{not-json", prefs.values[ProfileStore.KEY_PROFILE])
        assertEquals(0, prefs.commitAttempts)
    }

    @Test
    fun packageValidationMatchesBackupRuleWhileExistingAppIdsSurviveMigration() {
        val existing = listOf(
            "com.example.a",
            "com.google.android.tv.settings",
            "com.example.App_2",
            "A.B",
            "single",
        )
        existing.forEach { assertTrue("Expected valid app id: $it", ProfileValidator.isValidPackageId(it)) }
        val invalid = listOf(
            "1foo",
            "_foo",
            "com.1foo",
            "com._foo",
            "com..foo",
            "com.foo.",
            "-foo",
            "foo/bar",
            "foo bar",
        )
        invalid.forEach { assertFalse("Expected invalid package id: $it", ProfileValidator.isValidPackageId(it)) }

        val prefs = FakePreferences().apply {
            seedStringSet("visible_packages", existing.toSet())
            seedString("order", existing.joinToString(","))
        }
        val settings = Settings(prefs)
        assertEquals(existing.toSet(), settings.visiblePackages)
        assertEquals(existing, settings.order)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "city",
                    motionEnabled = false,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = setOf("com.example.a"),
                    order = listOf("com.example.a"),
                    nickname = "דנה",
                )
            ),
        )
        assertEquals(
            ProfileImportResult.Rejected(
                listOf(
                    ProfileValidationError.InvalidPackageId(
                        ProfileValidationError.PackageField.SELECTED,
                        "_legacy",
                    )
                )
            ),
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "city",
                    motionEnabled = false,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = setOf("_legacy"),
                    order = emptyList(),
                    nickname = "",
                )
            ),
        )
    }

    @Test
    fun localProfileDecoderClassifiesMalformedFutureAndUnknownFields() {
        val valid = ProfileCodec.encodeLocal(StoredProfile(ProfileSnapshot(), listOf("com.example.a")))
        assertTrue(ProfileCodec.decodeLocalDetailed(valid) is LocalProfileDecode.Valid)
        assertEquals(LocalProfileDecode.Malformed, ProfileCodec.decodeLocalDetailed("""{"schema":1,"wallpaperId":"""))
        assertEquals(LocalProfileDecode.Malformed, ProfileCodec.decodeLocalDetailed("{not-json"))
        assertEquals(LocalProfileDecode.Malformed, ProfileCodec.decodeLocalDetailed("{\"schema\":1}"))
        assertEquals(
            LocalProfileDecode.UnsupportedSchema(2),
            ProfileCodec.decodeLocalDetailed(valid.replace("\"schema\":1", "\"schema\":2")),
        )
        assertEquals(
            LocalProfileDecode.UnknownFields(setOf("extra")),
            ProfileCodec.decodeLocalDetailed(valid.dropLast(1) + ",\"extra\":true}"),
        )
    }

    @Test
    fun selectedAndAllWireModesRoundTripExplicitly() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        settings.visiblePackages = emptySet()
        assertTrue(
            (prefs.values[ProfileStore.KEY_PROFILE] as String).contains("\"selectionMode\":\"selected\"")
        )
        assertTrue(
            (prefs.values[ProfileStore.KEY_PROFILE] as String).contains("\"selectedPackages\":[]")
        )
        assertEquals(SelectionMode.SELECTED, Settings(prefs).profileSnapshot().selectionMode)

        settings.visiblePackages = null
        assertTrue(
            (prefs.values[ProfileStore.KEY_PROFILE] as String).contains("\"selectionMode\":\"all\"")
        )
        assertEquals(SelectionMode.ALL, Settings(prefs).profileSnapshot().selectionMode)
        assertNull(Settings(prefs).visiblePackages)
    }
}
