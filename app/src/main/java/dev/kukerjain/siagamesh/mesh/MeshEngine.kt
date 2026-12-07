package dev.kukerjain.siagamesh.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import dev.kukerjain.siagamesh.mesh.ble.BleTransport
import dev.kukerjain.siagamesh.mesh.ble.TransportListener
import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketType
import dev.kukerjain.siagamesh.mesh.protocol.SeenCache
import dev.kukerjain.siagamesh.profile.ProfileStore

/**
 * Otak mesh: menjalankan transport, mengurus hello, chat, ack, dan kirim ulang.
 * Semua logika jalan di satu thread [handler]; UI hanya membaca [MeshStore].
 */
class MeshEngine(
    private val context: Context,
    private val profile: ProfileStore,
    private val store: MeshStore,
) : TransportListener {

    private class Pending(val packet: Packet, var attempts: Int = 0)

    private val thread = HandlerThread("mesh-engine").apply { start() }
    private val handler = Handler(thread.looper)
    private val localId = profile.deviceId
    private val seen = SeenCache()
    private val pending = HashMap<Long, Pending>()
    private val linkPeers = HashMap<String, String?>()
    private var transport: BleTransport? = null
    private var receiverRegistered = false

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) handler.post(::reconcile)
        }
    }

    fun start() {
        handler.post {
            if (!receiverRegistered) {
                context.registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
                receiverRegistered = true
            }
            reconcile()
        }
    }

    /** Dipanggil ulang setelah izin berubah. */
    fun refresh() {
        handler.post(::reconcile)
    }

    fun shutdown() {
        handler.post {
            if (receiverRegistered) {
                try { context.unregisterReceiver(bluetoothReceiver) } catch (_: IllegalArgumentException) { }
                receiverRegistered = false
            }
            transport?.stop()
            transport = null
            handler.removeCallbacksAndMessages(null)
            pending.clear()
            linkPeers.clear()
            store.setStatus(MeshStatus.STOPPED)
            thread.quitSafely()
        }
    }

    /** Kirim [text] ke semua peer. Teks kosong diabaikan, yang terlalu panjang dipotong. */
    fun sendChat(text: String) {
        val clean = text.trim().let { t ->
            if (t.codePointCount(0, t.length) > Bodies.MAX_TEXT_CHARS) {
                t.substring(0, t.offsetByCodePoints(0, Bodies.MAX_TEXT_CHARS))
            } else t
        }
        if (clean.isEmpty()) return
        handler.post {
            val name = profile.displayName ?: DEFAULT_NAME
            val now = System.currentTimeMillis()
            val packet = Bodies.chat(localId, name, clean, now)
            store.addMessage(ChatMessage(packet.msgId, localId, name, clean, now, true, MessageState.SENDING))
            pending[packet.msgId] = Pending(packet)
            transmit(packet.msgId)
        }
    }

    // ---- status ----

    private fun reconcile() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        when {
            adapter == null -> stopTransport(MeshStatus.UNSUPPORTED)
            !MeshPermissions.allGranted(context) -> stopTransport(MeshStatus.NO_PERMISSION)
            !adapter.isEnabled -> stopTransport(MeshStatus.BLUETOOTH_OFF)
            transport != null -> store.setStatus(MeshStatus.RUNNING)
            else -> {
                val t = BleTransport(context, localId, handler, this)
                if (t.start()) {
                    transport = t
                    store.setStatus(MeshStatus.RUNNING)
                } else {
                    t.stop()
                    store.setStatus(MeshStatus.UNSUPPORTED)
                }
            }
        }
    }

    private fun stopTransport(status: MeshStatus) {
        transport?.stop()
        transport = null
        linkPeers.clear()
        store.setStatus(status)
    }

    // ---- kirim + kirim ulang ----

    private fun transmit(msgId: Long) {
        val item = pending[msgId] ?: return
        item.attempts++
        val t = transport
        t?.linkIds()?.forEach { t.send(it, item.packet) }
        handler.postDelayed({ retryOrFail(msgId) }, RETRY_DELAY_MS)
    }

    private fun retryOrFail(msgId: Long) {
        val item = pending[msgId] ?: return // sudah di-ack
        if (item.attempts >= MAX_ATTEMPTS) {
            pending.remove(msgId)
            store.setMessageState(msgId, MessageState.FAILED)
        } else {
            transmit(msgId)
        }
    }

    // ---- TransportListener ----

    override fun onPeerSighted(peerId: String) {
        store.peerSeen(peerId)
    }

    override fun onLinkUp(linkId: String, peerId: String?) {
        linkPeers[linkId] = peerId
        if (peerId != null) store.peerSeen(peerId, connected = true)
        val name = profile.displayName ?: DEFAULT_NAME
        transport?.send(linkId, Bodies.hello(localId, name, System.currentTimeMillis()))
        // Pesan yang belum di-ack langsung dicoba lewat koneksi baru.
        pending.values.forEach { transport?.send(linkId, it.packet) }
    }

    override fun onLinkDown(linkId: String) {
        val peerId = linkPeers.remove(linkId) ?: return
        if (linkPeers.values.none { it == peerId }) store.peerDisconnected(peerId)
    }

    override fun onPacket(linkId: String, packet: Packet) {
        if (packet.senderId == localId) return
        when (packet.type) {
            PacketType.HELLO -> {
                linkPeers[linkId] = packet.senderId
                store.peerSeen(packet.senderId, Bodies.readHello(packet).ifBlank { null }, connected = true)
            }
            PacketType.CHAT -> onChat(linkId, packet)
            PacketType.ACK -> Bodies.readAck(packet)?.let { acked ->
                if (pending.remove(acked) != null) store.setMessageState(acked, MessageState.DELIVERED)
            }
        }
    }

    private fun onChat(linkId: String, packet: Packet) {
        val chat = Bodies.readChat(packet) ?: return
        // Selalu ack, termasuk duplikat: ack sebelumnya mungkin hilang.
        transport?.send(linkId, Bodies.ack(localId, packet.msgId, System.currentTimeMillis()))
        if (!seen.markNew(packet.msgId)) return
        store.peerSeen(packet.senderId, connected = true)
        store.addMessage(
            ChatMessage(
                msgId = packet.msgId,
                senderId = packet.senderId,
                senderName = chat.name.ifBlank { store.nameOf(packet.senderId) ?: DEFAULT_NAME },
                text = chat.text,
                timestamp = packet.timestamp,
                mine = false,
                state = MessageState.RECEIVED,
            ),
        )
    }

    private companion object {
        const val DEFAULT_NAME = "Tanpa nama"
        const val RETRY_DELAY_MS = 3_000L
        const val MAX_ATTEMPTS = 4
    }
}
