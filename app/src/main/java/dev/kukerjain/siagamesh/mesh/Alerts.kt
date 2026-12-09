package dev.kukerjain.siagamesh.mesh

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.SiagaMeshApp
import dev.kukerjain.siagamesh.group.Group
import dev.kukerjain.siagamesh.ui.AbsenActivity
import dev.kukerjain.siagamesh.ui.InviteActivity
import dev.kukerjain.siagamesh.ui.SosAlertActivity

/**
 * Alarm dan notifikasi untuk SOS dan absen yang masuk.
 *
 * SOS: bunyi alarm berulang + getar + notifikasi prioritas tinggi dengan layar penuh.
 * Bila app sedang terbuka, layar SOS langsung dibuka. Alarm berhenti saat semua SOS dimatikan
 * pengguna, atau otomatis setelah [ALARM_MAX_MS] supaya baterai tidak habis.
 */
class Alerts(private val context: Context, private val store: MeshStore) {

    private val main = Handler(Looper.getMainLooper())
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var player: MediaPlayer? = null
    private val autoStop = Runnable { stopAlarm() }

    fun sosReceived(alert: SosAlert) {
        main.post {
            startAlarm()
            val open = Intent(context, SosAlertActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = PendingIntent.getActivity(
                context, REQUEST_SOS, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = builder(SiagaMeshApp.CHANNEL_SOS)
                .setSmallIcon(R.drawable.ic_stat_mesh)
                .setContentTitle(context.getString(R.string.notif_sos_title, alert.senderName))
                .setContentText(context.getString(R.string.notif_sos_text))
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(false)
                .build()
            notify(notificationId(NOTIF_SOS, alert.msgId), n)
            if ((context.applicationContext as SiagaMeshApp).isForeground) {
                try { context.startActivity(open) } catch (e: RuntimeException) { Log.w(TAG, "Layar SOS", e) }
            }
        }
    }

    /** Pengirim membatalkan SOS-nya. */
    fun sosCancelled(msgId: Long) {
        main.post {
            notifications.cancel(notificationId(NOTIF_SOS, msgId))
            if (store.incomingSos().isEmpty()) stopAlarm()
        }
    }

    fun inviteReceived(invite: PendingInvite) {
        main.post {
            val open = Intent(context, InviteActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = PendingIntent.getActivity(
                context, REQUEST_INVITE, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = builder(SiagaMeshApp.CHANNEL_INVITE)
                .setSmallIcon(R.drawable.ic_stat_mesh)
                .setContentTitle(context.getString(R.string.notif_invite_title, invite.group.name))
                .setContentText(context.getString(R.string.notif_invite_text, invite.fromName))
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .build()
            notify(notificationId(NOTIF_INVITE, invite.msgId), n)
            if ((context.applicationContext as SiagaMeshApp).isForeground) {
                try { context.startActivity(open) } catch (e: RuntimeException) { Log.w(TAG, "Layar undangan", e) }
            }
        }
    }

    fun inviteHandled(msgId: Long) {
        main.post { notifications.cancel(notificationId(NOTIF_INVITE, msgId)) }
    }

    fun absenReceived(group: Group, ownerName: String) {
        main.post {
            val open = AbsenActivity.intent(context, group.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                context, REQUEST_ABSEN, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = builder(SiagaMeshApp.CHANNEL_ABSEN)
                .setSmallIcon(R.drawable.ic_stat_mesh)
                .setContentTitle(context.getString(R.string.notif_absen_title, group.name))
                .setContentText(context.getString(R.string.notif_absen_text, ownerName))
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .build()
            notify(notificationId(NOTIF_ABSEN, group.id.hashCode().toLong()), n)
        }
    }

    /** Matikan satu SOS. Alarm berhenti bila tidak ada SOS lain yang menunggu. */
    fun dismissSos(msgId: Long) {
        store.removeIncomingSos(msgId)
        MeshService.dismissSos(msgId)
        main.post {
            notifications.cancel(notificationId(NOTIF_SOS, msgId))
            if (store.incomingSos().isEmpty()) stopAlarm()
        }
    }

    // ---- alarm ----

    private fun startAlarm() {
        main.removeCallbacks(autoStop)
        main.postDelayed(autoStop, ALARM_MAX_MS)
        vibrate()
        if (player != null) return
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            mp.setDataSource(context, uri)
            mp.isLooping = true
            mp.setOnErrorListener { p, _, _ -> p.release(); if (player === p) player = null; true }
            mp.prepare()
            mp.start()
            player = mp
        } catch (e: Exception) {
            // Tanpa suara pun layar dan getar tetap jalan.
            Log.w(TAG, "Alarm tidak bisa diputar", e)
        }
    }

    private fun stopAlarm() {
        main.removeCallbacks(autoStop)
        player?.let {
            try { it.stop() } catch (e: IllegalStateException) { Log.w(TAG, "stop", e) }
            it.release()
        }
        player = null
        vibrator()?.cancel()
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        val v = vibrator() ?: return
        if (!v.hasVibrator()) return
        val pattern = longArrayOf(0, 600, 400)
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, 0)) else v.vibrate(pattern, 0)
    }

    private fun vibrator(): Vibrator? = context.getSystemService(Vibrator::class.java)

    // ---- notifikasi ----

    @Suppress("DEPRECATION")
    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, channel)
        } else {
            Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH)
        }

    private fun notify(id: Int, n: Notification) {
        try { notifications.notify(id, n) } catch (e: SecurityException) { Log.w(TAG, "notify", e) }
    }

    private fun notificationId(base: Int, key: Long): Int = base + (key.hashCode() and 0xfffff)

    private companion object {
        const val TAG = "Alerts"
        const val ALARM_MAX_MS = 3 * 60_000L
        const val NOTIF_SOS = 0x100000
        const val NOTIF_ABSEN = 0x200000
        const val REQUEST_SOS = 40
        const val REQUEST_ABSEN = 41
        const val REQUEST_INVITE = 42
        const val NOTIF_INVITE = 0x300000
    }
}
