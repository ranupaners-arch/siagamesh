package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import dev.kukerjain.siagamesh.BuildConfig
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.mesh.MeshPermissions
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.profile.DeviceId
import dev.kukerjain.siagamesh.profile.ProfileStore

/**
 * Home: profil, status mesh, jumlah HP tersambung, dan peringatan izin.
 * Grup, SOS, dan absen menyusul di fase 2–3.
 */
class MainActivity : Activity(), MeshStore.Listener {

    private lateinit var profile: ProfileStore
    private lateinit var meshStatus: TextView
    private lateinit var meshToggle: Button
    private lateinit var peersSummary: TextView
    private lateinit var permissionWarning: View
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profile = ProfileStore(this)
        if (!profile.hasProfile) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.root).applySystemBarPadding()
        meshStatus = findViewById(R.id.mesh_status)
        meshToggle = findViewById(R.id.mesh_toggle)
        peersSummary = findViewById(R.id.peers_summary)
        permissionWarning = findViewById(R.id.permission_warning)

        findViewById<TextView>(R.id.device_id).text = DeviceId.pretty(profile.deviceId)
        findViewById<TextView>(R.id.version).text = getString(R.string.version_label, BuildConfig.VERSION_NAME)
        findViewById<Button>(R.id.edit_name).setOnClickListener {
            startActivity(OnboardingActivity.editIntent(this))
        }
        findViewById<Button>(R.id.permission_fix).setOnClickListener {
            startActivity(Intent(this, OnboardingActivity::class.java))
        }
        findViewById<Button>(R.id.open_chat).setOnClickListener {
            startActivity(Intent(this, ChatActivity::class.java))
        }
        meshToggle.setOnClickListener {
            if (MeshService.running) MeshService.stop(this) else MeshService.start(this)
            // Service berjalan async; render ulang sebentar lagi.
            handler.postDelayed(::render, 300)
        }

        // Mesh hidup otomatis saat app dibuka (activity di foreground → boleh start FGS).
        if (savedInstanceState == null) MeshService.start(this)
    }

    override fun onResume() {
        super.onResume()
        if (::meshStatus.isInitialized) {
            findViewById<TextView>(R.id.display_name).text = profile.displayName
            // Izin baru diberikan lewat onboarding: nyalakan ulang transport.
            if (MeshService.running && MeshService.store.status == MeshStatus.NO_PERMISSION &&
                MeshPermissions.allGranted(this)
            ) {
                MeshService.start(this)
            }
            MeshService.store.addListener(this)
            render()
        }
    }

    override fun onPause() {
        MeshService.store.removeListener(this)
        super.onPause()
    }

    override fun onMeshChanged() = render()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun render() {
        val on = MeshService.running
        val status = MeshService.store.status
        meshStatus.setText(
            when {
                !on -> R.string.mesh_off
                status == MeshStatus.NO_PERMISSION -> R.string.status_no_permission
                status == MeshStatus.BLUETOOTH_OFF -> R.string.status_bluetooth_off
                status == MeshStatus.UNSUPPORTED -> R.string.status_unsupported
                else -> R.string.mesh_on
            },
        )
        peersSummary.text = getString(R.string.peers_summary, MeshService.store.connectedCount())
        meshStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(
            when {
                !on -> R.drawable.ic_off
                status == MeshStatus.RUNNING || status == MeshStatus.STOPPED -> R.drawable.ic_check
                else -> R.drawable.ic_warning
            }, 0, 0, 0,
        )
        meshToggle.setText(if (on) R.string.mesh_stop else R.string.mesh_start)
        permissionWarning.visibility =
            if (MeshPermissions.allGranted(this)) View.GONE else View.VISIBLE
    }
}
