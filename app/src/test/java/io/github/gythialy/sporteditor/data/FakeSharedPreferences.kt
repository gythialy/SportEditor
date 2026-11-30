package io.github.gythialy.sporteditor.data

import android.content.SharedPreferences

/** Minimal JVM SharedPreferences used to verify durable write semantics. */
internal class FakeSharedPreferences : SharedPreferences {
    private val values = linkedMapOf<String, Any>()
    private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    /** Simulates a framework/local store that rejects the next write. */
    var failNextEdit = false

    @Synchronized
    override fun getAll(): MutableMap<String, *> = values.toMap().toMutableMap()

    override fun edit(): SharedPreferences.Editor = FakeEditor(this)

    @Synchronized
    override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue

    @Synchronized
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? {
        val stored = values[key] ?: return defValues
        @Suppress("UNCHECKED_CAST")
        return (stored as? Set<String>)?.toSet() ?: defValues
    }

    @Synchronized
    override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue

    @Synchronized
    override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue

    @Synchronized
    override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue

    @Synchronized
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue

    @Synchronized
    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener != null) listeners += listener
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener != null) listeners -= listener
    }

    @Synchronized
    internal fun commit(staged: Map<String, Any?>, cleared: Boolean, removeAll: Boolean): Boolean {
        if (failNextEdit) {
            failNextEdit = false
            return false
        }
        val changed = mutableSetOf<String>()
        if (removeAll) {
            changed += values.keys
            values.clear()
        }
        if (cleared) {
            changed += values.keys
            values.clear()
        }
        staged.forEach { (key, value) ->
            changed += key
            if (value == null) values.remove(key) else values[key] = value
        }
        listeners.toList().forEach { listener ->
            changed.forEach { listener.onSharedPreferenceChanged(this, it) }
        }
        return true
    }

    internal fun apply(staged: Map<String, Any?>, cleared: Boolean, removeAll: Boolean) {
        commit(staged, cleared, removeAll)
    }

    private class FakeEditor(private val owner: FakeSharedPreferences) : SharedPreferences.Editor {
        private val staged = linkedMapOf<String, Any?>()
        private var cleared = false
        private var removeAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = put(key, value)

        override fun putStringSet(key: String?, values: Set<String>?): SharedPreferences.Editor = put(key, values?.toSet())

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value)

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value)

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value)

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value)

        override fun remove(key: String?): SharedPreferences.Editor = put(key, null)

        override fun clear(): SharedPreferences.Editor {
            removeAll = true
            return this
        }

        override fun commit(): Boolean = owner.commit(staged, cleared, removeAll)

        override fun apply() = owner.apply(staged, cleared, removeAll)

        private fun put(key: String?, value: Any?): SharedPreferences.Editor {
            staged[key as String] = value
            return this
        }
    }
}
