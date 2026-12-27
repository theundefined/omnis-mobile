package com.theundefined.omnis.data.local

import android.content.SharedPreferences

/** Zapis w pamięci zamiast EncryptedSharedPreferences (Keystore nie istnieje na JVM). */
class FakeSharedPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): Map<String, *> = values.toMap()

    override fun getString(key: String, defValue: String?): String? =
        values[key] as String? ?: defValue

    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? = unsupported()

    override fun getInt(key: String, defValue: Int): Int = unsupported()

    override fun getLong(key: String, defValue: Long): Long = unsupported()

    override fun getFloat(key: String, defValue: Float): Float = unsupported()

    override fun getBoolean(key: String, defValue: Boolean): Boolean = unsupported()

    override fun contains(key: String): Boolean = key in values

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) = Unit

    override fun edit(): SharedPreferences.Editor = Editor()

    private fun unsupported(): Nothing = error("AccountManager zapisuje wyłącznie napisy")

    private inner class Editor : SharedPreferences.Editor {
        private val changes = mutableListOf<() -> Unit>()

        private fun change(block: () -> Unit) = apply { changes += block }

        override fun putString(key: String, value: String?) = change { values[key] = value }

        override fun remove(key: String) = change { values.remove(key) }

        override fun clear() = change { values.clear() }

        override fun putStringSet(key: String, value: Set<String>?) = unsupported()

        override fun putInt(key: String, value: Int) = unsupported()

        override fun putLong(key: String, value: Long) = unsupported()

        override fun putFloat(key: String, value: Float) = unsupported()

        override fun putBoolean(key: String, value: Boolean) = unsupported()

        override fun commit(): Boolean {
            changes.forEach { it() }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
