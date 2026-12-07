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
    private val alerts: Alerts,
) : TransportListener {

    /**
     * Paket yang menunggu ack dan dikirim ulang. [packet] sudah terenkripsi, jadi kirim ulang
     * tidak perlu enkripsi lagi.
     */
    private class Pending(
        val groupId: String,
        val packet: Packet,
        val onAcked: () -> Unit,
        val onFailed: () -> Unit,
        var attempts: Int = 0,
    )

    /** Paket siaran (SOS atau poll absen) yang diulang berkala; [attempts] menghitung pengiriman. */
    private class Repeating(val msgId: Long, val packet: Packet, var attempts: Int = 0)

    /** Hasil permintaan kirim SOS. */
    enum class SosResult { SENT, MESH_OFF, GROUP_MISSING, ALREADY_ACTIVE }

    private val thread = HandlerThread("mesh-engine").apply { start() }
    private val handler = Handler(thread.looper)
    private val localId = profile.deviceId
    private val seen = SeenCache()
    private val pending = HashMap<Long, Pending>()
    private val sosOut = HashMap<String, Repeating>()
    private val pollOut = HashMap<String, Repeating>()
    private val replyPending = HashMap<String, Long>()
    private val sosLimiter = SosLimiter()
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
            sosOut.keys.toList().forEach { endSos(it) }
            pollOut.clear()
            replyPending.clear()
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
            val msgId = plain.msgId
            pending[msgId] = Pending(
                group.id, sealed,
                onAcked = { store.setMessageState(group.id, msgId, MessageState.DELIVERED) },
                onFailed = { store.setMessageState(group.id, msgId, MessageState.FAILED) },
            )
            transmit(msgId)
        }
    }

    // ---- SOS ----

    /**
     * Kirim SOS ke [groupId]. Diulang tiap [SOS_RETRY_MS] sampai [SOS_MAX_ATTEMPTS] kali atau dibatalkan,
     * dan langsung dikirim ke koneksi baru. Pemeriksaan dilakukan di thread pemanggil supaya UI
     * dapat hasilnya segera.
     */
    fun sendSos(groupId: String): SosResult {
        if (groups.get(groupId) == null) return SosResult.GROUP_MISSING
        if (store.status != MeshStatus.RUNNING) return SosResult.MESH_OFF
        if (store.outgoingSos(groupId)?.active == true) return SosResult.ALREADY_ACTIVE
        handler.post {
            val group = groups.get(groupId) ?: return@post
            if (sosOut.containsKey(groupId)) return@post
            val now = System.currentTimeMillis()
            val plain = Bodies.sos(localId, group.id, profile.displayName ?: DEFAULT_NAME, now)
            val sealed = seal(plain, group) ?: return@post
            sosOut[group.id] = Repeating(plain.msgId, sealed)
            store.setOutgoingSos(OutgoingSos(group.id, plain.msgId, now, active = true))
            sosTick(group.id, plain.msgId)
        }
        return SosResult.SENT
    }

    /** Hentikan pengulangan SOS. Penerima yang sudah menerima tetap melihat alarmnya sampai mereka matikan. */
    fun cancelSos(groupId: String) {
        handler.post { endSos(groupId) }
    }

    private fun endSos(groupId: String) {
        val out = sosOut.remove(groupId) ?: return
        store.endOutgoingSos(groupId, out.msgId)
    }

    private fun sosTick(groupId: String, msgId: Long) {
        val out = sosOut[groupId]?.takeIf { it.msgId == msgId } ?: return
        if (out.attempts >= SOS_MAX_ATTEMPTS) { endSos(groupId); return }
        out.attempts++
        val t = transport
        t?.linkIds()?.forEach { t.send(it, out.packet) }
        handler.postDelayed({ sosTick(groupId, msgId) }, SOS_RETRY_MS)
    }

    // ---- Absen ----

    /** Ketua mengirim poll absen baru. @return false bila bukan ketua grup ini atau mesh mati. */
    fun startAbsen(groupId: String): Boolean {
        val group = groups.get(groupId) ?: return false
        if (!group.isOwner(localId) || store.status != MeshStatus.RUNNING) return false
        handler.post {
            val now = System.currentTimeMillis()
            val name = profile.displayName ?: DEFAULT_NAME
            val plain = Bodies.absen(localId, group.id, name, now)
            val sealed = seal(plain, group) ?: return@post
            pollOut[group.id] = Repeating(plain.msgId, sealed)
            store.setPoll(Poll(group.id, plain.msgId, localId, name, now))
            pollTick(group.id, plain.msgId)
        }
        return true
    }

    private fun pollTick(groupId: String, msgId: Long) {
        val out = pollOut[groupId]?.takeIf { it.msgId == msgId } ?: return
        if (out.attempts >= POLL_MAX_ATTEMPTS) return // tetap tersimpan untuk koneksi baru
        out.attempts++
        val t = transport
        t?.linkIds()?.forEach { t.send(it, out.packet) }
        handler.postDelayed({ pollTick(groupId, msgId) }, POLL_RETRY_MS)
    }

    /** Anggota menjawab poll [pollId]. Jawaban dikirim ulang sampai ketua mengonfirmasi. */
    fun replyAbsen(groupId: String, pollId: Long, status: AbsenStatus) {
        handler.post {
            val group = groups.get(groupId) ?: return@post
            if (store.poll(groupId)?.pollId != pollId) return@post
            val plain = Bodies.absenReply(localId, group.id, pollId, status, System.currentTimeMillis())
            val sealed = seal(plain, group) ?: return@post
            replyPending.remove(groupId)?.let { pending.remove(it) } // jawaban lama diganti
            val msgId = plain.msgId
            replyPending[groupId] = msgId
            store.setMyReply(group.id, pollId, status, delivered = false)
            pending[msgId] = Pending(
                group.id, sealed,
                onAcked = { store.setMyReply(group.id, pollId, status, delivered = true) },
                onFailed = { },
            )
            transmit(msgId)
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
            item.onFailed()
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
        sosOut.values.forEach { transport?.send(linkId, it.packet) }
        pollOut.values.forEach { transport?.send(linkId, it.packet) }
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
            PacketType.ACK -> onAck(group, plain)
            PacketType.SOS -> onSos(linkId, group, plain)
            PacketType.ABSEN -> onAbsen(group, plain)
            PacketType.ABSEN_REPLY -> onAbsenReply(linkId, group, plain)
        }
    }

    private fun ack(linkId: String, group: Group, msgId: Long) {
        seal(Bodies.ack(localId, group.id, msgId, System.currentTimeMillis()), group)
            ?.let { transport?.send(linkId, it) }
    }

    private fun onAck(group: Group, packet: Packet) {
        val acked = Bodies.readAck(packet) ?: return
        val item = pending[acked]
        if (item != null && item.groupId == group.id) {
            pending.remove(acked)
            item.onAcked()
            return
        }
        // Ack SOS tetap dihitung setelah pengulangan berhenti; store memeriksa msgId-nya.
        store.addSosAck(group.id, acked, packet.senderId)
    }

    private fun onSos(linkId: String, group: Group, packet: Packet) {
        // Selalu ack, termasuk duplikat: pengirim terus mengulang sampai ack sampai.
        ack(linkId, group, packet.msgId)
        if (!seen.markNew(packet.msgId)) return
        // Batasi banjir: satu SOS baru per pengirim per 10 detik.
        if (!sosLimiter.allow("in:${group.id}:${packet.senderId}", System.currentTimeMillis())) return
        val name = Bodies.readSos(packet).ifBlank { store.nameOf(packet.senderId) ?: DEFAULT_NAME }
        store.peerSeen(packet.senderId, connected = true, groupId = group.id)
        val alert = SosAlert(group.id, packet.msgId, packet.senderId, name, packet.timestamp)
        store.addIncomingSos(alert)
        alerts.sosReceived(group, alert)
    }

    private fun onAbsen(group: Group, packet: Packet) {
        if (packet.senderId != group.ownerId) return // hanya ketua yang boleh memulai absen
        if (!seen.markNew(packet.msgId)) return
        val name = Bodies.readAbsen(packet).ifBlank { store.nameOf(packet.senderId) ?: DEFAULT_NAME }
        store.peerSeen(packet.senderId, connected = true, groupId = group.id)
        val isNew = store.setPoll(Poll(group.id, packet.msgId, packet.senderId, name, packet.timestamp))
        if (isNew) alerts.absenReceived(group, name)
    }

    private fun onAbsenReply(linkId: String, group: Group, packet: Packet) {
        if (!group.isOwner(localId)) return // hanya ketua yang mengumpulkan jawaban
        val reply = Bodies.readAbsenReply(packet) ?: return
        ack(linkId, group, packet.msgId)
        if (!seen.markNew(packet.msgId)) return
        store.peerSeen(packet.senderId, connected = true, groupId = group.id)
        store.addPollReply(group.id, reply.pollId, packet.senderId, AbsenReply(reply.status, packet.timestamp))
    }

    private fun onHello(linkId: String, group: Group, packet: Packet) {
        val hello = Bodies.readHello(packet) ?: return
        linkPeers[linkId] = packet.senderId
        store.peerSeen(packet.senderId, hello.name.ifBlank { null }, connected = true, groupId = group.id)
    }

    private fun onChat(linkId: String, group: Group, packet: Packet) {
        val chat = Bodies.readChat(packet) ?: return
        // Selalu ack, termasuk duplikat: ack sebelumnya mungkin hilang.
        ack(linkId, group, packet.msgId)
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
        const val SOS_RETRY_MS = 4_000L
        /** 30 × 4 detik = 2 menit pengulangan. */
        const val SOS_MAX_ATTEMPTS = 30
        const val POLL_RETRY_MS = 5_000L
        const val POLL_MAX_ATTEMPTS = 6
    }
}
