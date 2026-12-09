package dev.kukerjain.siagamesh.ui

import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.kukerjain.siagamesh.BuildConfig
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.mesh.MeshPermissions
import dev.kukerjain.siagamesh.mesh.MeshPrefs
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.MeshStatus
import dev.kukerjain.siagamesh.mesh.MeshStore
import dev.kukerjain.siagamesh.profile.ProfileStore

/**
 * Beranda: SOS (tanpa perlu grup), SOS dan undangan yang masuk, peringatan yang bisa membuat
 * SOS gagal, status mesh, daftar grup, dan profil.
 */
class MainActivity : Activity(), MeshStore.Listener {

    private lateinit var profile: ProfileStore
    private lateinit var meshStatus: TextView
    private lateinit var meshToggle: Button
    private lateinit var peersSummary: TextView
    private lateinit var warnings: ViewGroup
    private lateinit var incomingSos: Button
    private lateinit var incomingInvite: Button
    private lateinit var sos: SosControl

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
        warnings = findViewById(R.id.warnings)
        incomingSos = findViewById(R.id.incoming_sos)
        incomingInvite = findViewById(R.id.incoming_invite)
        sos = SosControl(
            this, findViewById(R.id.sos_button), findViewById(R.id.sos_status_box),
            findViewById(R.id.sos_status), findViewById(R.id.sos_cancel),
        )
        sos.attach()

        findViewById<TextView>(R.id.fingerprint).text = app.identity.fingerprint
        findViewById<TextView>(R.id.version).text = getString(R.string.version_label, BuildConfig.VERSION_NAME)
        findViewById<Button>(R.id.edit_name).setOnClickListener {
            startActivity(OnboardingActivity.editIntent(this))
        }
        findViewById<Button>(R.id.battery_guide).setOnClickListener {
            startActivity(Intent(this, BatteryGuideActivity::class.java))
        }
        findViewById<Button>(R.id.create_group).setOnClickListener {
            startActivity(Intent(this, CreateGroupActivity::class.java))
        }
        findViewById<Button>(R.id.join_group).setOnClickListener {
            startActivity(Intent(this, JoinGroupActivity::class.java))
        }
        incomingSos.setOnClickListener { startActivity(Intent(this, SosAlertActivity::class.java)) }
        incomingInvite.setOnClickListener { startActivity(Intent(this, InviteActivity::class.java)) }
        meshToggle.setOnClickListener {
            if (MeshService.running) {
                MeshPrefs.setEnabled(this, false)
                MeshService.stop(this)
            } else {
                MeshPrefs.setEnabled(this, true)
                startMeshOrAskPermission()
            }
            // Service berjalan async; render ulang sebentar lagi.
            meshToggle.postDelayed(::render, 300)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::meshStatus.isInitialized) return
        findViewById<TextView>(R.id.display_name).text = profile.displayName
        // Mesh hidup otomatis kecuali pengguna mematikannya. Juga menangkap izin yang baru diberikan.
        if (MeshPrefs.isEnabled(this) && MeshPermissions.radioGranted(this)) MeshService.start(this)
        MeshService.store.addListener(this)
        render()
    }

    override fun onPause() {
        MeshService.store.removeListener(this)
        if (::sos.isInitialized) sos.detach()
        super.onPause()
    }

    override fun onMeshChanged() = render()

    private fun startMeshOrAskPermission() {
        if (MeshPermissions.radioGranted(this)) MeshService.start(this)
        else startActivity(Intent(this, OnboardingActivity::class.java))
    }

    private fun render() {
        val store = MeshService.store
        sos.render()
        renderIncoming()
        renderWarnings()
        renderGroups()

        MeshStatusText.apply(meshStatus)
        val nearby = store.peers().filter { it.connected }
        peersSummary.text = if (nearby.isEmpty()) {
            getString(R.string.nearby_none)
        } else {
            getString(R.string.nearby_count, nearby.size, nearby.joinToString(", ") { it.name ?: getString(R.string.peer_unnamed) })
        }
        meshToggle.setText(if (MeshService.running) R.string.mesh_stop else R.string.mesh_start)
    }

    private fun renderIncoming() {
        val alerts = MeshService.store.incomingSos()
        incomingSos.visibility = if (alerts.isEmpty()) View.GONE else View.VISIBLE
        if (alerts.isNotEmpty()) {
            incomingSos.text = if (alerts.size == 1) {
                getString(R.string.incoming_sos_one, alerts[0].senderName)
            } else {
                getString(R.string.incoming_sos_many, alerts.size)
            }
        }
        val invites = MeshService.store.invites()
        incomingInvite.visibility = if (invites.isEmpty()) View.GONE else View.VISIBLE
        if (invites.isNotEmpty()) {
            incomingInvite.text = getString(R.string.incoming_invite, invites[0].fromName, invites[0].group.name)
        }
    }

    /** Tampilkan hanya masalah yang benar-benar ada, urut dari yang paling membuat SOS gagal. */
    private fun renderWarnings() {
        warnings.removeAllViews()
        val store = MeshService.store
        val radioOk = MeshPermissions.radioGranted(this)
        if (!radioOk) {
            addWarning(R.string.warn_radio, R.string.permission_fix) {
                startActivity(Intent(this, OnboardingActivity::class.java))
            }
        } else if (!MeshService.running) {
            addWarning(R.string.warn_mesh_off, R.string.mesh_start) {
                MeshPrefs.setEnabled(this, true)
                MeshService.start(this)
                meshToggle.postDelayed(::render, 300)
            }
        }
        if (radioOk && MeshService.running && store.status == MeshStatus.BLUETOOTH_OFF) {
            addWarning(R.string.warn_bluetooth, R.string.warn_bluetooth_action) {
                open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
        }
        if (radioOk && MeshPermissions.locationServiceRequired() && !MeshPermissions.locationServiceOn(this)) {
            addWarning(R.string.warn_location, R.string.warn_location_action) {
                open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
        }
        if (MeshService.running && !store.canAdvertise) addWarning(R.string.warn_no_advertise, 0, null)
        if (!MeshPermissions.notificationsGranted(this)) {
            addWarning(R.string.warn_notifications, R.string.warn_open_settings) { openNotificationSettings() }
        }
        if (Build.VERSION.SDK_INT >= 34 && !getSystemService(NotificationManager::class.java).canUseFullScreenIntent()) {
            addWarning(R.string.warn_full_screen, R.string.warn_open_settings) {
                open(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.fromParts("package", packageName, null)))
            }
        }
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            addWarning(R.string.warn_battery, R.string.battery_guide_open) {
                startActivity(Intent(this, BatteryGuideActivity::class.java))
            }
        }
    }

    private fun addWarning(text: Int, action: Int, onClick: (() -> Unit)?) {
        val view = LayoutInflater.from(this).inflate(R.layout.item_warning, warnings, false)
        view.findViewById<TextView>(R.id.warning_text).setText(text)
        val button = view.findViewById<Button>(R.id.warning_action)
        if (onClick == null || action == 0) {
            button.visibility = View.GONE
        } else {
            button.setText(action)
            button.setOnClickListener { onClick() }
        }
        warnings.addView(view)
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        open(intent)
    }

    /** Buka layar pengaturan; bila OEM tidak punya layar itu, buka info app. */
    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: RuntimeException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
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
}
