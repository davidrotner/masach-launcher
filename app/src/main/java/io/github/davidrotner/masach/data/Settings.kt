package io.github.davidrotner.masach.data

import android.content.Context
import io.github.davidrotner.masach.data.profile.AndroidProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileConditionalImportResult
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileStorageRead
import io.github.davidrotner.masach.data.profile.ProfileStore
import io.github.davidrotner.masach.data.profile.ProfileValidator
import io.github.davidrotner.masach.data.profile.RemoteAppliedReceipt
import io.github.davidrotner.masach.data.profile.RemoteProfileApplyResult
import io.github.davidrotner.masach.data.profile.RemoteProfileState
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.data.profile.StorePersonalWallpaperProfilePort
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperProfilePort
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection
import io.github.davidrotner.masach.util.HebrewDate

/**
 * Local preferences backed by the versioned `profile` schema. Raw 1.0/1.1
 * preference keys are migrated lazily and remain readable through the same
 * properties used by existing callers.
 */
class Settings internal constructor(
    private val store: ProfileStore,
) {
    constructor(context: Context) : this(
        ProfileStore(
            AndroidProfilePreferences(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
        )
    )

    internal constructor(preferences: ProfilePreferences) : this(ProfileStore(preferences))

    var wallpaperIndex: Int
        get() {
            val id = store.readSnapshot().wallpaperId
            val index = Wallpapers.all.indexOfFirst { it.id == id }
            return if (index >= 0) index else Wallpapers.DEFAULT_INDEX
        }
        set(value) {
            val index = value.coerceIn(0, Wallpapers.all.lastIndex)
            store.updateSnapshot { it.copy(wallpaperId = Wallpapers.all[index].id) }
        }

    /** Stable wallpaper id from the original 1.0 carousel order. */
    var wallpaperId: String
        get() = store.readSnapshot().wallpaperId
        set(value) {
            require(ProfileValidator.isKnownWallpaperId(value)) { "Unknown wallpaper id: $value" }
            store.updateSnapshot { it.copy(wallpaperId = value) }
        }

    /** Off by default: a static screen is the fastest screen on this box. */
    var motionEnabled: Boolean
        get() = store.readSnapshot().motionEnabled
        set(value) {
            store.updateSnapshot { it.copy(motionEnabled = value) }
        }

    // Null keeps the initial all-apps view until the first explicit selection.
    // An empty set is explicit `selected` mode with nothing visible; never all.
    var visiblePackages: Set<String>?
        get() = store.readSnapshot().let { snapshot ->
            when (snapshot.selectionMode) {
                SelectionMode.ALL -> null
                SelectionMode.SELECTED -> snapshot.selectedPackages
            }
        }
        set(value) {
            if (value == null) {
                store.updateSnapshot {
                    it.copy(
                        selectionMode = SelectionMode.ALL,
                        selectedPackages = emptySet(),
                        hiddenPackages = emptySet(),
                    )
                }
            } else {
                val packages = value.toSet()
                store.updateSnapshot {
                    it.copy(
                        selectionMode = SelectionMode.SELECTED,
                        selectedPackages = packages,
                        hiddenPackages = emptySet(),
                    )
                }
            }
        }

    var order: List<String>
        get() = store.readSnapshot().order
        set(value) {
            store.updateSnapshot { it.copy(order = value.toList()) }
        }

    /** Per-tile hidden IDs applied from a 2.1 profile commit. */
    var hiddenPackages: Set<String>
        get() = store.readSnapshot().hiddenPackages
        set(value) {
            val hidden = value.toSet()
            store.updateSnapshot { it.copy(hiddenPackages = hidden) }
        }

    val roomName: String
        get() = store.readSnapshot().roomName

    var recent: List<String>
        get() = store.readRecent()
        set(value) {
            store.updateRecent(value.take(20))
        }

    // Private local profile value; empty on a fresh public install for a generic greeting.
    // Normalize through HebrewDate so writes, reads and the greeting share one policy.
    var nickname: String
        get() = HebrewDate.cleanNickname(store.readSnapshot().nickname)
        set(value) {
            val cleaned = HebrewDate.cleanNickname(value)
            store.updateSnapshot { it.copy(nickname = cleaned) }
        }

    /**
     * Typed exportable snapshot for P3. Excludes `recent` and all non-profile
     * preference keys (pairing data, keys, approvals, usage and secrets).
     */
    fun profileSnapshot(): ProfileSnapshot = store.readSnapshot()

    /**
     * Validates then atomically replaces only the profile fields. `recent` and
     * any unrelated/secret preference keys remain untouched. Invalid input
     * returns [ProfileImportResult.Rejected] without writing anything.
     */
    fun importProfile(snapshot: ProfileSnapshot): ProfileImportResult =
        store.importSnapshot(snapshot)

    /** Durable remote profile revision and last remote baseline for 2.1 commits. */
    internal fun remoteProfileState(): RemoteProfileState = store.readRemoteProfileState()

    /** Atomically applies a validated 2.1 commit, preserving history and private keys. */
    internal fun applyRemoteProfile(
        expectedRevision: Long,
        snapshot: ProfileSnapshot,
        requestId: String? = null,
        operationFingerprint: String? = null,
        completedAt: java.time.Instant? = null,
    ): RemoteProfileApplyResult = store.applyRemoteProfile(
        expectedRevision = expectedRevision,
        proposed = snapshot,
        requestId = requestId,
        operationFingerprint = operationFingerprint,
        completedAt = completedAt,
    )

    internal fun remoteAppliedReceipt(): RemoteAppliedReceipt? = store.readRemoteAppliedReceipt()

    /** Read-only snapshot and availability for backup preview/export/apply. */
    internal fun profileSnapshotForBackup(): ProfileStorageRead = store.readForBackup()

    /**
     * Side-effect-free committed private personal-wallpaper selection. Null
     * means no selection or unreadable profile storage (fail closed for Home).
     */
    val personalWallpaperSelection: PersonalWallpaperSelection?
        get() = store.readPersonalWallpaperSelectionOrNull()

    internal fun readPersonalWallpaperSelectionForPort(): PersonalWallpaperSelection? =
        store.readPersonalWallpaperSelectionForPort()

    internal fun commitPersonalWallpaperSelection(
        expectedCurrent: PersonalWallpaperSelection?,
        next: PersonalWallpaperSelection,
    ): Boolean = store.commitPersonalWallpaperSelection(expectedCurrent, next)

    /** Real profile-store port for the personal wallpaper storage/controller. */
    fun personalWallpaperProfilePort(): PersonalWallpaperProfilePort =
        StorePersonalWallpaperProfilePort(this)

    internal fun commitProfileAndPersonalWallpaperSelectionIfUnchanged(
        expectedBaseline: ProfileSnapshot,
        snapshot: ProfileSnapshot,
        expectedSelection: PersonalWallpaperSelection?,
        nextSelection: PersonalWallpaperSelection?,
    ): io.github.davidrotner.masach.data.profile.PersonalWallpaperProfileCommitResult = store
        .commitProfileAndPersonalWallpaperSelectionIfUnchanged(
            expectedBaseline = expectedBaseline,
            snapshot = snapshot,
            expectedSelection = expectedSelection,
            nextSelection = nextSelection,
        )

    /** Atomic expected-baseline import used by confirmed backup restore. */
    internal fun importProfileIfUnchanged(
        expectedBaseline: ProfileSnapshot,
        snapshot: ProfileSnapshot,
    ): ProfileConditionalImportResult =
        store.importSnapshotIfUnchanged(snapshot, expectedBaseline)

    private companion object {
        const val PREFS_NAME = "masach"
    }
}
