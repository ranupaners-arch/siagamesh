package dev.kukerjain.siagamesh.mesh

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.SiagaMeshApp
import dev.kukerjain.siagamesh.app
import dev.kukerjain.siagamesh.profile.ProfileStore
import dev.kukerjain.siagamesh.ui.MainActivity

/**
 * Foreground service yang menjaga mesh tetap hidup saat layar mati / app di background.
 * Menjalankan [MeshEngine] (transport BLE). Dimulai dari app, dan otomatis setelah HP restart
 * ([BootReceiver]) selama pengguna tidak mematikan mesh.
 */
class MeshService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            MeshPrefs.setEnabled(this, false)
            stopMesh()
            return START_NOT_STICKY
        }
        return try {
            goForeground()
            running = true
            val current = engine
                ?: MeshEngine(applicationContext, ProfileStore(this), app.groups, app.identity, store, app.alerts, app.sosVault)
                    .also { engine = it; it.start() }
            current.refresh()
            START_STICKY
        } catch (e: RuntimeException) {
            // Mis. ForegroundServiceStartNotAllowedException (Android 12+) bila dimulai dari background.
            Log.w(TAG, "Gagal masuk foreground", e)
            stopMesh()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        running = false
        shutdownEngine()
        super.onDestroy()
    }

    private fun goForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun shutdownEngine() {
        engine?.shutdown()
        engine = null
    }

    private fun stopMesh() {
        running = false
        shutdownEngine()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, MeshService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, SiagaMeshApp.CHANNEL_MESH_STATUS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_mesh)
            .setContentTitle(getString(R.string.notif_mesh_title))
            .setContentText(getString(R.string.notif_mesh_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(null as Icon?, getString(R.string.notif_mesh_stop), stop).build(),
            )
            .build()
    }

    companion object {
        private const val TAG = "MeshService"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "dev.kukerjain.siagamesh.action.STOP_MESH"

        /** Service sedang hidup. Status radio/peer ada di [store]. */
        @Volatile
        var running: Boolean = false
            private set

        /** Keadaan mesh untuk UI. Hidup selama proses, jadi riwayat chat bertahan antar-layar. */
        val store = MeshStore()

        @Volatile
        private var engine: MeshEngine? = null

        /** @return false bila mesh sedang tidak aktif sehingga pesan tidak dikirim. */
        fun sendChat(groupId: String, text: String): Boolean {
            val e = engine ?: return false
            e.sendChat(groupId, text)
            return true
        }

        /**
         * Kirim SOS publik. Bila mesh belum jalan (izin belum ada, Bluetooth mati, service belum
         * hidup), SOS tetap disimpan dan dikirim otomatis begitu mesh hidup.
         */
        fun sendSos(context: Context): MeshEngine.SosResult {
            engine?.let { return it.sendSos() }
            if (store.outgoingSos() != null) return MeshEngine.SosResult.ALREADY_ACTIVE
            val app = context.app
            MeshEngine.createSos(context.applicationContext, app.identity, ProfileStore(context), app.sosVault, store)
            MeshPrefs.setEnabled(context, true)
            start(context)
            return MeshEngine.SosResult.QUEUED
        }

        fun cancelSos(context: Context) {
            val e = engine
            if (e != null) {
                e.cancelSos()
            } else {
                val app = context.app
                MeshEngine.createCancel(app.identity, ProfileStore(context), app.sosVault, store)
            }
        }

        fun dismissSos(msgId: Long) {
            engine?.dismissSos(msgId)
        }

        /** Undang tetangga ke grup. [onResult] dipanggil di thread utama. */
        fun invite(groupId: String, peerId: String, onResult: (MeshEngine.InviteResult, String?) -> Unit) {
            val e = engine ?: return onResult(MeshEngine.InviteResult.MESH_OFF, null)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            e.invite(groupId, peerId) { r, code -> main.post { onResult(r, code) } }
        }

        /** @return false bila bukan ketua grup ini atau mesh mati. */
        fun startAbsen(groupId: String): Boolean = engine?.startAbsen(groupId) ?: false

        fun replyAbsen(groupId: String, pollId: Long, status: AbsenStatus) {
            engine?.replyAbsen(groupId, pollId, status)
        }

        /** Beri tahu mesh bahwa daftar grup berubah (bila mesh sedang jalan). */
        fun groupsChanged() {
            engine?.onGroupsChanged()
        }

        /**
         * @return false bila tidak dimulai. Android 14+ menolak service tipe connectedDevice tanpa
         * izin Bluetooth, dan app akan crash bila startForeground gagal, jadi jangan dicoba.
         */
        fun start(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 34 && !MeshPermissions.radioGranted(context)) return false
            val intent = Intent(context, MeshService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: RuntimeException) {
                // Mis. dimulai dari background tanpa pengecualian (Android 12+).
                Log.w(TAG, "Mesh tidak bisa dimulai", e)
                false
            }
        }

        fun stop(context: Context) {
            if (!running) return
            context.startService(Intent(context, MeshService::class.java).setAction(ACTION_STOP))
        }
    }
}
