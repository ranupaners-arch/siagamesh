package dev.kukerjain.siagamesh.storage

import android.content.Context

/** Penyimpanan kunci-nilai kecil. Antarmuka tipis supaya logika bisa dites di JVM tanpa SharedPreferences. */
interface KeyValueStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/** Implementasi di atas SharedPreferences privat app (backup dimatikan di manifest). */
class PrefsStorage(context: Context, name: String) : KeyValueStorage {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    // commit() agar kunci tidak hilang bila proses mati tepat setelah dibuat.
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).commit()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }
}
