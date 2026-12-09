package dev.kukerjain.siagamesh

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import dev.kukerjain.siagamesh.crypto.Identity
import dev.kukerjain.siagamesh.group.GroupStore
import dev.kukerjain.siagamesh.mesh.Alerts
import dev.kukerjain.siagamesh.mesh.MeshService
import dev.kukerjain.siagamesh.mesh.SosVault
import dev.kukerjain.siagamesh.storage.PrefsStorage

class SiagaMeshApp : Application() {

    /** Grup yang diikuti perangkat ini. */
    val groups: GroupStore by lazy { GroupStore(PrefsStorage(this, "groups")) }

    /** Key pair ECDH perangkat. */
    val identity: Identity by lazy { Identity(PrefsStorage(this, "identity")) }

    /** SOS yang disimpan dan diteruskan; bertahan walau app dimatikan. */
    val sosVault: SosVault by lazy { SosVault(PrefsStorage(this, "sos")) }

    /** Alarm SOS dan notifikasi absen. */
    val alerts: Alerts by lazy { Alerts(this, MeshService.store) }

    private var startedActivities = 0

    /** Ada activity app ini yang sedang terlihat. Hanya diubah dari thread utama. */
    @Volatile
    var isForeground = false
        private set

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { startedActivities++; isForeground = true }
            override fun onActivityStopped(activity: Activity) { startedActivities--; isForeground = startedActivities > 0 }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val meshStatus = NotificationChannel(
            CHANNEL_MESH_STATUS,
            getString(R.string.channel_mesh_status),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.channel_mesh_status_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(meshStatus)

        // Suara SOS diputar sendiri oleh Alerts (stream alarm), jadi channel dibuat senyap.
        val sos = NotificationChannel(
            CHANNEL_SOS,
            getString(R.string.channel_sos),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = getString(R.string.channel_sos_desc)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(sos)

        val absen = NotificationChannel(
            CHANNEL_ABSEN,
            getString(R.string.channel_absen),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { description = getString(R.string.channel_absen_desc) }
        manager.createNotificationChannel(absen)

        val invite = NotificationChannel(
            CHANNEL_INVITE,
            getString(R.string.channel_invite),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { description = getString(R.string.channel_invite_desc) }
        manager.createNotificationChannel(invite)
    }

    companion object {
        const val CHANNEL_MESH_STATUS = "mesh_status"
        const val CHANNEL_SOS = "sos"
        const val CHANNEL_ABSEN = "absen"
        const val CHANNEL_INVITE = "undangan"
    }
}

val Context.app: SiagaMeshApp get() = applicationContext as SiagaMeshApp
