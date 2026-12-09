package dev.kukerjain.siagamesh.mesh

import android.content.Context

/** Pilihan pengguna soal mesh yang harus bertahan setelah restart. */
object MeshPrefs {
    private const val PREFS = "mesh"
    private const val KEY_ENABLED = "enabled"

    /** Mesh menyala kecuali pengguna sengaja mematikannya. */
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }
}
