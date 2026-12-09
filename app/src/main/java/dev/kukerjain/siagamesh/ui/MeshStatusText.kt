package dev.kukerjain.siagamesh.ui

import android.widget.TextView
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus

/** Teks + ikon status mesh yang sama di semua layar. Ikon, teks, dan warna, bukan warna saja. */
object MeshStatusText {
    fun apply(view: TextView) {
        val store = MeshService.store
        val (text, icon) = when {
            !MeshService.running || store.status == MeshStatus.STOPPED -> R.string.mesh_off to R.drawable.ic_off
            store.status == MeshStatus.NO_PERMISSION -> R.string.status_no_permission to R.drawable.ic_warning
            store.status == MeshStatus.BLUETOOTH_OFF -> R.string.status_bluetooth_off to R.drawable.ic_warning
            store.status == MeshStatus.UNSUPPORTED -> R.string.status_unsupported to R.drawable.ic_warning
            store.status == MeshStatus.LOCATION_OFF -> R.string.status_location_off to R.drawable.ic_warning
            !store.canAdvertise -> R.string.status_no_advertise to R.drawable.ic_warning
            else -> R.string.mesh_on to R.drawable.ic_check
        }
        view.setText(text)
        view.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
    }
}
