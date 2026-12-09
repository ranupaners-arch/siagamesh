package dev.kukerjain.siagamesh.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.mesh.MeshEngine
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus
import java.text.DateFormat
import java.util.Date

/**
 * Tombol SOS dan kotak statusnya, dipakai di beranda dan layar chat.
 *
 * Tekan tahan [HOLD_MS] lalu konfirmasi, supaya tidak terkirim karena salah sentuh. Pengguna
 * pembaca layar tidak bisa menahan, jadi bagi mereka ketuk dua kali langsung membuka konfirmasi.
 */
class SosControl(
    private val activity: Activity,
    private val button: Button,
    private val statusBox: View,
    private val status: TextView,
    private val cancel: View,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var fired = false
    private val holdDone = Runnable {
        fired = true
        button.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        button.setText(R.string.sos_button)
        button.isPressed = false
        confirm()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    fired = false
                    v.isPressed = true
                    button.setText(R.string.sos_holding)
                    handler.postDelayed(holdDone, HOLD_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(holdDone)
                    v.isPressed = false
                    button.setText(R.string.sos_button)
                    if (event.actionMasked == MotionEvent.ACTION_UP && !fired) toast(R.string.sos_hint, Toast.LENGTH_SHORT)
                }
            }
            true
        }
        button.setOnClickListener {
            if (activity.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) confirm()
            else toast(R.string.sos_hint, Toast.LENGTH_SHORT)
        }
        cancel.setOnClickListener { confirmCancel() }
    }

    fun detach() {
        handler.removeCallbacks(holdDone)
    }

    fun render() {
        val sos = MeshService.store.outgoingSos()
        if (sos == null) {
            statusBox.visibility = View.GONE
            return
        }
        statusBox.visibility = View.VISIBLE
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(sos.startedAt))
        val n = sos.ackers.size
        val meshUp = MeshService.running &&
            (MeshService.store.status == MeshStatus.RUNNING || MeshService.store.status == MeshStatus.LOCATION_OFF)
        status.text = when {
            !meshUp -> activity.getString(R.string.sos_status_waiting, time)
            n == 0 -> activity.getString(R.string.sos_status_none, time)
            else -> activity.getString(R.string.sos_status_count, time, n)
        }
    }

    private fun confirm() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.sos_confirm_title)
            .setMessage(R.string.sos_confirm_message)
            .setPositiveButton(R.string.sos_confirm_send) { _, _ ->
                when (MeshService.sendSos(activity)) {
                    MeshEngine.SosResult.SENT -> Unit
                    MeshEngine.SosResult.QUEUED -> toast(R.string.sos_queued, Toast.LENGTH_LONG)
                    MeshEngine.SosResult.ALREADY_ACTIVE -> toast(R.string.sos_already, Toast.LENGTH_LONG)
                }
                render()
            }
            .setNegativeButton(R.string.sos_confirm_cancel, null)
            .show()
    }

    private fun confirmCancel() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.sos_cancel_title)
            .setMessage(R.string.sos_cancel_message)
            .setPositiveButton(R.string.sos_cancel_confirm) { _, _ ->
                MeshService.cancelSos(activity)
                render()
            }
            .setNegativeButton(R.string.sos_cancel_keep, null)
            .show()
    }

    private fun toast(message: Int, length: Int) = Toast.makeText(activity, message, length).show()

    private companion object {
        const val HOLD_MS = 1000L
    }
}
