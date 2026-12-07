package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.kukerjain.siagamesh.BuildConfig
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.mesh.MeshPermissions
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.profile.DeviceId
import dev.kukerjain.siagamesh.profile.ProfileStore

/**
 * Home: profil, status mesh, daftar grup, dan peringatan izin.
 * SOS dan absen menyusul di fase 3.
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
        findViewById<Button>(R.id.create_group).setOnClickListener {
            startActivity(Intent(this, CreateGroupActivity::class.java))
        }
        findViewById<Button>(R.id.join_group).setOnClickListener {
            startActivity(Intent(this, JoinGroupActivity::class.java))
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

    private fun renderGroups() {
        val list = findViewById<ViewGroup>(R.id.groups_list)
        list.removeAllViews()
        val groups = app.groups.list()
        findViewById<View>(R.id.groups_empty).visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(this)
        for (group in groups) {
            val owner = group.isOwner(profile.deviceId)
            val row = inflater.inflate(R.layout.item_group, list, false) as Button
            row.text = getString(if (owner) R.string.group_row_owner else R.string.group_row, group.name)
            row.contentDescription = getString(R.string.group_row_description, row.text)
            row.setOnClickListener { startActivity(ChatActivity.intent(this, group.id)) }
            list.addView(row)
        }
    }

    private fun render() {
        renderGroups()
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
