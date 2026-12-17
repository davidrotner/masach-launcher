package io.github.davidrotner.masach.data.profile

import android.content.SharedPreferences

/** Small abstraction over SharedPreferences so profile logic stays JVM-testable. */
internal interface ProfilePreferences {
    /**
     * Identity used to share one lock/state table across every profile store
     * wrapping the same preferences. Defaults to this wrapper for fakes.
     */
    val lockKey: Any
        get() = this

    fun contains(key: String): Boolean
    fun getString(key: String, defaultValue: String?): String?
    fun getInt(key: String, defaultValue: Int): Int
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>?
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun remove(key: String): Editor
        fun commit(): Boolean
        fun apply()
    }
}

internal class AndroidProfilePreferences(
    private val prefs: SharedPreferences,
) : ProfilePreferences {
    override val lockKey: Any
        get() = prefs

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun getString(key: String, defaultValue: String?): String? =
        try {
            prefs.getString(key, defaultValue)
        } catch (_: ClassCastException) {
            defaultValue
        }

    override fun getInt(key: String, defaultValue: Int): Int =
        try {
            prefs.getInt(key, defaultValue)
        } catch (_: ClassCastException) {
            defaultValue
        }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        try {
            prefs.getBoolean(key, defaultValue)
        } catch (_: ClassCastException) {
            defaultValue
        }

    override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
        try {
            prefs.getStringSet(key, defaultValue)?.toSet()
        } catch (_: ClassCastException) {
            defaultValue
        }

    override fun edit(): ProfilePreferences.Editor = AndroidEditor(prefs.edit())

    private class AndroidEditor(
        private val editor: SharedPreferences.Editor,
    ) : ProfilePreferences.Editor {
        override fun putString(key: String, value: String?): ProfilePreferences.Editor {
            editor.putString(key, value)
            return this
        }

        override fun remove(key: String): ProfilePreferences.Editor {
            editor.remove(key)
            return this
        }

        override fun commit(): Boolean = editor.commit()

        override fun apply() = editor.apply()
    }
}
