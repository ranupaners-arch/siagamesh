package dev.kukerjain.siagamesh.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.kukerjain.siagamesh.profile.ProfileStore

/**
 * Nyalakan mesh setelah HP restart atau app diperbarui, supaya SOS orang lain tetap diterima
 * walau app belum dibuka. Android mengizinkan service connectedDevice dimulai dari sini.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            else -> return
        }
        if (!ProfileStore(context).hasProfile) return
        if (!MeshPrefs.isEnabled(context)) return
        MeshService.start(context)
    }
}
