package dev.kukerjain.siagamesh.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import dev.kukerjain.siagamesh.crypto.Identity
import dev.kukerjain.siagamesh.group.Group
import dev.kukerjain.siagamesh.group.GroupStore
import dev.kukerjain.siagamesh.mesh.ble.BleTransport
import dev.kukerjain.siagamesh.mesh.ble.TransportListener
import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketSealer
import dev.kukerjain.siagamesh.mesh.protocol.PacketType
import dev.kukerjain.siagamesh.mesh.protocol.SeenCache
import dev.kukerjain.siagamesh.profile.ProfileStore

/**
 * Otak mesh: menjalankan transport, mengurus hello, chat, ack, dan kirim ulang.
 * Semua paket dienkripsi dengan channel key grup; paket dari grup yang tidak kita ikuti
 * atau yang gagal didekripsi dibuang tanpa bekas.
 * Semua logika jalan di satu thread [handler]; UI hanya membaca [MeshStore].
 */
class MeshEngine(
    private val context: Context,
    private val profile: ProfileStore,
    private val groups: GroupStore,
    private val identity: Identity,
    private val store: MeshStore,
) : TransportListener {

    /** [packet] sudah terenkripsi, jadi kirim ulang tidak perlu enkripsi lagi. */
    private class Pending(val groupId: String, val packet: Packet, var attempts: Int = 0)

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

    /** Dipanggil setelah grup dibuat atau diikuti: umumkan diri di grup itu ke semua koneksi. */
    fun onGroupsChanged() {
        handler.post {
            val t = transport ?: return@post
            t.linkIds().forEach { announce(it) }
        }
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

    /** Kirim [text] ke anggota [groupId]. Teks kosong diabaikan, yang terlalu panjang dipotong. */
    fun sendChat(groupId: String, text: String) {
        val clean = text.trim().let { t ->
            if (t.codePointCount(0, t.length) > Bodies.MAX_TEXT_CHARS) {
                t.substring(0, t.offsetByCodePoints(0, Bodies.MAX_TEXT_CHARS))
            } else t
        }
        if (clean.isEmpty()) return
        handler.post {
            val group = groups.get(groupId) ?: return@post
            val name = profile.displayName ?: DEFAULT_NAME
            val now = System.currentTimeMillis()
            val plain = Bodies.chat(localId, group.id, name, clean, now)
            val sealed = seal(plain, group) ?: return@post
            store.addMessage(
                ChatMessage(group.id, plain.msgId, localId, name, clean, now, true, MessageState.SENDING),
            )
            pending[plain.msgId] = Pending(group.id, sealed)
            transmit(plain.msgId)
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

    // ---- kirim ----

    private fun seal(plain: Packet, group: Group): Packet? = try {
        PacketSealer.seal(plain, group.key)
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Kirim hello untuk setiap grup kita lewat [linkId], supaya anggota grup saling mengenali. */
    private fun announce(linkId: String) {
        val name = profile.displayName ?: DEFAULT_NAME
        val now = System.currentTimeMillis()
        val key = identity.publicKey
        for (group in groups.list()) {
            val hello = seal(Bodies.hello(localId, group.id, key, name, now), group) ?: continue
            transport?.send(linkId, hello)
        }
    }

    private fun transmit(msgId: Long) {
        val item = pending[msgId] ?: return
        if (groups.get(item.groupId) == null) { // grup sudah ditinggalkan
            pending.remove(msgId)
            return
        }
        item.attempts++
        val t = transport
        t?.linkIds()?.forEach { t.send(it, item.packet) }
        handler.postDelayed({ retryOrFail(msgId) }, RETRY_DELAY_MS)
    }

    private fun retryOrFail(msgId: Long) {
        val item = pending[msgId] ?: return // sudah di-ack
        if (item.attempts >= MAX_ATTEMPTS) {
            pending.remove(msgId)
            store.setMessageState(item.groupId, msgId, MessageState.FAILED)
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
        announce(linkId)
        // Pesan yang belum di-ack langsung dicoba lewat koneksi baru.
        pending.values.forEach { transport?.send(linkId, it.packet) }
    }

    override fun onLinkDown(linkId: String) {
        val peerId = linkPeers.remove(linkId) ?: return
        if (linkPeers.values.none { it == peerId }) store.peerDisconnected(peerId)
    }

    override fun onPacket(linkId: String, packet: Packet) {
        val group = groups.get(packet.groupId) ?: return // bukan grup kita
        val plain = PacketSealer.open(packet, group.key) ?: return // kunci salah atau paket diubah
        if (plain.senderId == localId) return
        when (plain.type) {
            PacketType.HELLO -> onHello(linkId, group, plain)
            PacketType.CHAT -> onChat(linkId, group, plain)
            PacketType.ACK -> Bodies.readAck(plain)?.let { acked ->
                val item = pending[acked]
                if (item != null && item.groupId == group.id) {
                    pending.remove(acked)
                    store.setMessageState(group.id, acked, MessageState.DELIVERED)
                }
            }
        }
    }

    private fun onHello(linkId: String, group: Group, packet: Packet) {
        val hello = Bodies.readHello(packet) ?: return
        linkPeers[linkId] = packet.senderId
        store.peerSeen(packet.senderId, hello.name.ifBlank { null }, connected = true, groupId = group.id)
    }

    private fun onChat(linkId: String, group: Group, packet: Packet) {
        val chat = Bodies.readChat(packet) ?: return
        // Selalu ack, termasuk duplikat: ack sebelumnya mungkin hilang.
        seal(Bodies.ack(localId, group.id, packet.msgId, System.currentTimeMillis()), group)
            ?.let { transport?.send(linkId, it) }
        if (!seen.markNew(packet.msgId)) return
        store.peerSeen(packet.senderId, connected = true, groupId = group.id)
        store.addMessage(
            ChatMessage(
                groupId = group.id,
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
