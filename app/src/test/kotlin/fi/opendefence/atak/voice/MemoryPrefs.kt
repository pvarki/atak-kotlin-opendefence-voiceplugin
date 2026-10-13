// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.SharedPreferences

/** SharedPreferences in memory; [commits] counts synchronous writes. */
internal class MemoryPrefs : SharedPreferences {
    val values = mutableMapOf<String, Any?>()
    var commits = 0

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()

    override fun getString(
        key: String,
        defValue: String?,
    ): String? = values[key] as String? ?: defValue

    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = throw UnsupportedOperationException()

    override fun getInt(
        key: String,
        defValue: Int,
    ): Int = throw UnsupportedOperationException()

    override fun getLong(
        key: String,
        defValue: Long,
    ): Long = throw UnsupportedOperationException()

    override fun getFloat(
        key: String,
        defValue: Float,
    ): Float = throw UnsupportedOperationException()

    override fun getBoolean(
        key: String,
        defValue: Boolean,
    ): Boolean = throw UnsupportedOperationException()

    override fun contains(key: String) = key in values

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    private inner class Editor : SharedPreferences.Editor {
        private val puts = mutableMapOf<String, Any?>()
        private val removes = mutableSetOf<String>()

        override fun putString(
            key: String,
            value: String?,
        ) = apply { puts[key] = value }

        override fun putStringSet(
            key: String,
            values: MutableSet<String>?,
        ) = throw UnsupportedOperationException()

        override fun putInt(
            key: String,
            value: Int,
        ) = throw UnsupportedOperationException()

        override fun putLong(
            key: String,
            value: Long,
        ) = throw UnsupportedOperationException()

        override fun putFloat(
            key: String,
            value: Float,
        ) = throw UnsupportedOperationException()

        override fun putBoolean(
            key: String,
            value: Boolean,
        ) = throw UnsupportedOperationException()

        override fun remove(key: String) = apply { removes += key }

        override fun clear() = throw UnsupportedOperationException()

        override fun commit(): Boolean {
            commits++
            write()
            return true
        }

        override fun apply() = write()

        // Removes first, then puts, as Android's editor does; a null put removes.
        private fun write() {
            removes.forEach(values::remove)
            puts.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
        }
    }
}
