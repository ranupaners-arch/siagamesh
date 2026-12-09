package dev.kukerjain.siagamesh.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import dev.kukerjain.siagamesh.crypto.Identity
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.group.Group
import dev.kukerjain.siagamesh.group.GroupInvite
import dev.kukerjain.siagamesh.group.GroupStore
import dev.kukerjain.siagamesh.mesh.ble.BleTransport
import dev.kukerjain.siagamesh.mesh.ble.TransportListener
import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketSealer
import dev.kukerjain.siagamesh.mesh.protocol.PacketType
import dev.kukerjain.siagamesh.mesh.protocol.PublicBodies
import dev.kukerjain.siagamesh.mesh.protocol.SeenCache
import dev.kukerjain.siagamesh.mesh.protocol.SignedBody
import dev.kukerjain.siagamesh.profile.ProfileStore
import kotlin.random.Random

/**
 * Otak mesh: menjalankan transport, mengurus paket grup (hello, chat, ack, absen) dan paket
 * publik (hello publik, SOS, undangan), relay multi-hop, kirim ulang, dan simpan-teruskan SOS.
 *
 * - Paket grup terenkripsi channel key. HP yang bukan anggota tetap meneruskannya tanpa bisa membaca.
 * - Paket publik ditandatangani ECDSA; yang tanda tangannya tidak sah dibuang dan tidak diteruskan.
 * - Setiap paket diteruskan paling banyak sekali per HP (dedupe msgId), dengan ttl turun tiap hop.
 *
 * Semua logika jalan di satu thread [handler]; UI hanya membaca [MeshStore].
 */
class MeshEngine(
    private val context: Context,
    private val profile: ProfileStore,
    private val groups: GroupStore,
    private val identity: Identity,
    private val store: MeshStore,
    private val alerts: Alerts,
    private val vault: SosVault,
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

    /** Paket yang diulang berkala; [attempts] menghitung pengiriman. */
    private class Repeating(val msgId: Long, val packet: Packet, var attempts: Int = 0)

    enum class SosResult {
        /** Dikirim ke mesh yang sedang aktif. */
        SENT,
        /** Disimpan; dikirim begitu Bluetooth/izin siap atau HP lain terlihat. */
        QUEUED,
        ALREADY_ACTIVE,
    }

    enum class InviteResult { SENT, MESH_OFF, NOT_NEARBY, GROUP_MISSING }

    private val thread = HandlerThread("mesh-engine").apply { start() }
    private val handler = Handler(thread.looper)
    private val localId = profile.deviceId
    private val seen = SeenCache()
    private val foreignSeen = SeenCache()
    private val ackBudget = AckBudget()
    private val sosAckBudget = AckBudget(maxPerMsg = 1)
    private val relayLimiter = RateLimiter(capacity = 40, refillPerSecond = 4.0)
    private val sosPerSender = SosLimiter()
    private val sosGlobal = RateLimiter(capacity = 20, refillPerSecond = 20 / 60.0)
    private val pending = HashMap<Long, Pending>()
    private var sosOut: Repeating? = null
    private var cancelOut: Repeating? = null
    private val pollOut = HashMap<String, Repeating>()
    private val replyPending = HashMap<String, Long>()
    private val linkPeers = HashMap<String, String?>()
    private var transport: BleTransport? = null
    private var receiverRegistered = false

    private val radioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handler.post(::reconcile)
        }
    }

    fun start() {
        handler.post {
            if (!receiverRegistered) {
                val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
                if (MeshPermissions.locationServiceRequired()) filter.addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
                context.registerReceiver(radioReceiver, filter)
                receiverRegistered = true
            }
            restoreSos()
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
            t.linkIds().forEach { announceGroups(it) }
        }
    }

    fun shutdown() {
        handler.post {
            if (receiverRegistered) {
                try { context.unregisterReceiver(radioReceiver) } catch (_: IllegalArgumentException) { }
                receiverRegistered = false
            }
            transport?.stop()
            transport = null
            handler.removeCallbacksAndMessages(null)
            pending.clear()
            pollOut.clear()
            replyPending.clear()
            linkPeers.clear()
            // SOS kita tetap tersimpan di vault dan dilanjutkan saat mesh hidup lagi.
            sosOut = null
            cancelOut = null
            store.setStatus(MeshStatus.STOPPED)
            thread.quitSafely()
        }
    }

    // ---- chat ----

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
            seen.markNew(plain.msgId)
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

    // ---- SOS publik ----

    /**
     * Kirim SOS ke semua HP SiagaMesh di sekitar. SOS disimpan dulu, jadi tetap terkirim begitu
     * Bluetooth menyala atau HP lain terlihat, termasuk setelah app dimatikan sistem.
     */
    fun sendSos(): SosResult {
        if (store.outgoingSos() != null) return SosResult.ALREADY_ACTIVE
        val result = if (isTransmitting()) SosResult.SENT else SosResult.QUEUED
        handler.post {
            if (sosOut != null || store.outgoingSos() != null) return@post
            val packet = createSos(context, identity, profile, vault, store) ?: return@post
            cancelOut = null
            startSosRepeat(packet)
        }
        return result
    }

    /** Batalkan SOS kita (salah tekan atau sudah aman). Pembatalan ikut disimpan dan diteruskan. */
    fun cancelSos() {
        handler.post {
            sosOut = null
            val packet = createCancel(identity, profile, vault, store) ?: return@post
            val rep = Repeating(packet.msgId, packet)
            cancelOut = rep
            cancelTick(rep)
        }
    }

    /** Pengguna mematikan alarm SOS [msgId]: jangan bunyikan lagi walau dibawa HP lain. */
    fun dismissSos(msgId: Long) {
        handler.post { vault.dismiss(msgId) }
    }

    private fun startSosRepeat(packet: Packet) {
        val rep = Repeating(packet.msgId, packet)
        sosOut = rep
        sosTick(rep)
    }

    /** Tiap 4 detik selama 2 menit pertama, lalu tiap 30 detik sampai SOS kedaluwarsa. */
    private fun sosTick(rep: Repeating) {
        if (sosOut !== rep) return
        if (System.currentTimeMillis() - rep.packet.timestamp > SosRules.KEEP_MS) {
            sosOut = null
            store.setOutgoingSos(null)
            return
        }
        rep.attempts++
        broadcast(rep.packet.copy(ttl = Packet.DEFAULT_TTL), except = null)
        val delay = if (rep.attempts < SOS_FAST_ATTEMPTS) SOS_FAST_MS else SOS_SLOW_MS
        handler.postDelayed({ sosTick(rep) }, delay)
    }

    private fun cancelTick(rep: Repeating) {
        if (cancelOut !== rep || rep.attempts >= CANCEL_ATTEMPTS) return
        rep.attempts++
        broadcast(rep.packet.copy(ttl = Packet.DEFAULT_TTL), except = null)
        handler.postDelayed({ cancelTick(rep) }, SOS_FAST_MS)
    }

    /** Pulihkan SOS dari vault setelah app/HP restart: SOS kita dilanjutkan, SOS masuk ditampilkan lagi tanpa alarm. */
    private fun restoreSos() {
        val stored = vault.all()
        val myKey = identity.publicKey
        val cancels = HashMap<Long, ByteArray>() // msgId SOS → key pembatal
        for (s in stored) {
            if (s.packet.type != PacketType.SOS_CANCEL) continue
            val opened = SignedBody.open(s.packet) ?: continue
            PublicBodies.readMsgRef(opened.payload)?.let { cancels[it] = opened.publicKey }
        }
        for (s in stored) {
            val p = s.packet
            if (p.type != PacketType.SOS_PUBLIC) continue
            val opened = SignedBody.open(p) ?: continue
            val cancelled = cancels[p.msgId]?.contentEquals(opened.publicKey) == true
            if (cancelled) continue
            if (opened.publicKey.contentEquals(myKey)) {
                if (sosOut == null) {
                    startSosRepeat(p)
                    store.setOutgoingSos(OutgoingSos(p.msgId, p.timestamp))
                }
            } else if (!vault.isDismissed(p.msgId) && SosRules.isFresh(p.timestamp, System.currentTimeMillis())) {
                toAlert(p, opened)?.let { store.addIncomingSos(it) }
            }
        }
    }

    // ---- undangan ----

    /**
     * Undang tetangga [peerId] ke [groupId]. Kode grup dienkripsi ECDH ke public key peer,
     * jadi HP lain yang meneruskan tidak bisa membacanya.
     * @return kode konfirmasi 4 angka, atau null bila gagal (lihat [InviteResult]).
     */
    fun invite(groupId: String, peerId: String, onResult: (InviteResult, String?) -> Unit) {
        handler.post {
            val group = groups.get(groupId)
            val peer = store.peer(peerId)
            val key = peer?.publicKey
            val t = transport
            when {
                group == null -> onResult(InviteResult.GROUP_MISSING, null)
                t == null -> onResult(InviteResult.MESH_OFF, null)
                key == null || !peer.connected -> onResult(InviteResult.NOT_NEARBY, null)
                else -> try {
                    val payload = PublicBodies.invite(identity, peerId, key, GroupInvite.encode(group))
                    // Penerima tetangga langsung; ttl 2 untuk jaga-jaga bila koneksinya lewat HP lain.
                    val packet = SignedBody.sign(
                        identity, PacketType.GROUP_INVITE, INVITE_TTL, localId, System.currentTimeMillis(), payload,
                    )
                    foreignSeen.markNew(DedupeKey.publicKey(packet.msgId, identity.publicKey))
                    broadcast(packet, except = null)
                    onResult(InviteResult.SENT, PublicBodies.confirmCode(identity.publicKey, key, group.id))
                } catch (e: Exception) {
                    Log.w(TAG, "Undangan gagal", e)
                    onResult(InviteResult.NOT_NEARBY, null)
                }
            }
        }
    }

    // ---- absen ----

    /** Ketua mengirim poll absen baru. @return false bila bukan ketua grup ini atau mesh mati. */
    fun startAbsen(groupId: String): Boolean {
        val group = groups.get(groupId) ?: return false
        if (!group.isOwner(localId) || !isTransmitting()) return false
        handler.post {
            val now = System.currentTimeMillis()
            val name = profile.displayName ?: DEFAULT_NAME
            val plain = Bodies.absen(localId, group.id, name, now)
            val sealed = seal(plain, group) ?: return@post
            seen.markNew(plain.msgId)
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
        broadcast(out.packet, except = null)
        handler.postDelayed({ pollTick(groupId, msgId) }, POLL_RETRY_MS)
    }

    /** Anggota menjawab poll [pollId]. Jawaban dikirim ulang sampai ketua mengonfirmasi. */
    fun replyAbsen(groupId: String, pollId: Long, status: AbsenStatus) {
        handler.post {
            val group = groups.get(groupId) ?: return@post
            if (store.poll(groupId)?.pollId != pollId) return@post
            val plain = Bodies.absenReply(localId, group.id, pollId, status, System.currentTimeMillis())
            val sealed = seal(plain, group) ?: return@post
            seen.markNew(plain.msgId)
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

    private fun isTransmitting(): Boolean =
        store.status == MeshStatus.RUNNING || store.status == MeshStatus.LOCATION_OFF

    private fun reconcile() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        when {
            adapter == null -> stopTransport(MeshStatus.UNSUPPORTED)
            !MeshPermissions.radioGranted(context) -> stopTransport(MeshStatus.NO_PERMISSION)
            !adapter.isEnabled -> stopTransport(MeshStatus.BLUETOOTH_OFF)
            else -> {
                if (transport == null) {
                    val t = BleTransport(context, localId, handler, this)
                    if (!t.start()) {
                        t.stop()
                        store.setStatus(MeshStatus.UNSUPPORTED)
                        return
                    }
                    transport = t
                }
                // Lokasi mati (Android 11 ke bawah): scan tidak jalan, tapi HP lain masih bisa
                // menyambung ke kita, jadi transport tetap hidup.
                store.setStatus(
                    if (MeshPermissions.locationServiceOn(context)) MeshStatus.RUNNING else MeshStatus.LOCATION_OFF,
                )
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

    private fun broadcast(packet: Packet, except: String?) {
        val t = transport ?: return
        t.linkIds().forEach { if (it != except) t.send(it, packet) }
    }

    /**
     * Teruskan [packet] (ttl sudah diturunkan) ke semua koneksi kecuali asalnya, setelah jeda acak
     * supaya HP-HP yang menerima bersamaan tidak memancar berbarengan.
     */
    private fun relay(packet: Packet, from: String) {
        if (packet.ttl <= 0) return
        handler.postDelayed({ broadcast(packet, except = from) }, Random.nextLong(RELAY_JITTER_MIN_MS, RELAY_JITTER_MAX_MS))
    }

    private fun relayLimited(packet: Packet, from: String) {
        if (relayLimiter.allow(from, System.currentTimeMillis())) relay(packet, from)
    }

    /** Kirim hello untuk setiap grup kita dan hello publik lewat [linkId]. */
    private fun announce(linkId: String) {
        val t = transport ?: return
        try {
            val hello = SignedBody.sign(
                identity, PacketType.PUBLIC_HELLO, 0, localId, System.currentTimeMillis(),
                PublicBodies.hello(profile.displayName ?: DEFAULT_NAME),
            )
            t.send(linkId, hello)
        } catch (e: Exception) {
            Log.w(TAG, "Hello publik gagal", e)
        }
        announceGroups(linkId)
    }

    private fun announceGroups(linkId: String) {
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
        broadcast(item.packet, except = null)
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

    override fun onAdvertisingChanged(ok: Boolean) {
        store.setCanAdvertise(ok)
    }

    override fun onLinkUp(linkId: String, peerId: String?) {
        linkPeers[linkId] = peerId
        if (peerId != null) store.peerSeen(peerId, connected = true)
        announce(linkId)
        val t = transport ?: return
        // Simpan-teruskan: SOS dan pembatalan yang kita bawa langsung diberikan ke HP baru ini.
        vault.forwardable().forEach { t.send(linkId, it.copy(ttl = Packet.DEFAULT_TTL)) }
        // Pesan yang belum di-ack langsung dicoba lewat koneksi baru.
        pending.values.forEach { t.send(linkId, it.packet) }
        pollOut.values.forEach { t.send(linkId, it.packet) }
    }

    override fun onLinkDown(linkId: String) {
        val peerId = linkPeers.remove(linkId) ?: return
        if (linkPeers.values.none { it == peerId }) store.peerDisconnected(peerId)
    }

    override fun onPacket(linkId: String, packet: Packet) {
        if (packet.senderId == localId) return // gema paket kita sendiri
        if (packet.type.isPublic) onPublicPacket(linkId, packet) else onGroupPacket(linkId, packet)
    }

    // ---- paket grup ----

    private fun onGroupPacket(linkId: String, packet: Packet) {
        val group = groups.get(packet.groupId)
        if (group == null) {
            // Bukan grup kita: teruskan saja (tidak bisa dibaca), sekali per msgId, dengan batas laju.
            if (packet.type != PacketType.HELLO && foreignSeen.markNew(packet.msgId)) {
                relayLimited(packet.copy(ttl = packet.ttl - 1), linkId)
            }
            return
        }
        val plain = PacketSealer.open(packet, group.key) ?: return // kunci salah atau paket diubah
        if (plain.type == PacketType.HELLO) {
            onHello(linkId, group, plain)
            return
        }
        val first = seen.markNew(packet.msgId)
        if (first) relay(packet.copy(ttl = packet.ttl - 1), linkId)
        when (plain.type) {
            PacketType.CHAT -> onChat(group, plain, first)
            PacketType.ACK -> if (first) onAck(group, plain)
            PacketType.ABSEN -> if (first) onAbsen(group, plain)
            PacketType.ABSEN_REPLY -> onAbsenReply(group, plain, first)
            else -> Unit
        }
    }

    /** Ack dikirim ke seluruh mesh (ttl penuh) supaya sampai ke pengirim lewat relay. */
    private fun ack(group: Group, msgId: Long, first: Boolean) {
        if (!first && !ackBudget.take(msgId)) return
        val packet = seal(Bodies.ack(localId, group.id, msgId, System.currentTimeMillis()), group) ?: return
        seen.markNew(packet.msgId)
        broadcast(packet, except = null)
    }

    private fun onAck(group: Group, packet: Packet) {
        val acked = Bodies.readAck(packet) ?: return
        val item = pending[acked]
        if (item != null && item.groupId == group.id) {
            pending.remove(acked)
            item.onAcked()
        }
    }

    private fun onAbsen(group: Group, packet: Packet) {
        if (packet.senderId != group.ownerId) return // hanya ketua yang boleh memulai absen
        val name = Bodies.readAbsen(packet).ifBlank { store.nameOf(packet.senderId) ?: DEFAULT_NAME }
        store.peerSeen(packet.senderId, groupId = group.id)
        val isNew = store.setPoll(Poll(group.id, packet.msgId, packet.senderId, name, packet.timestamp))
        if (isNew) alerts.absenReceived(group, name)
    }

    private fun onAbsenReply(group: Group, packet: Packet, first: Boolean) {
        if (!group.isOwner(localId)) return // hanya ketua yang mengumpulkan jawaban
        val reply = Bodies.readAbsenReply(packet) ?: return
        ack(group, packet.msgId, first)
        if (!first) return
        store.peerSeen(packet.senderId, groupId = group.id)
        store.addPollReply(group.id, reply.pollId, packet.senderId, AbsenReply(reply.status, packet.timestamp))
    }

    private fun onHello(linkId: String, group: Group, packet: Packet) {
        val hello = Bodies.readHello(packet) ?: return
        linkPeers[linkId] = packet.senderId
        store.peerSeen(packet.senderId, hello.name.ifBlank { null }, connected = true, groupId = group.id)
    }

    private fun onChat(group: Group, packet: Packet, first: Boolean) {
        val chat = Bodies.readChat(packet) ?: return
        // Duplikat tetap di-ack (terbatas): ack sebelumnya mungkin hilang.
        ack(group, packet.msgId, first)
        if (!first) return
        store.peerSeen(packet.senderId, groupId = group.id)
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

    // ---- paket publik ----

    private fun onPublicPacket(linkId: String, packet: Packet) {
        val opened = SignedBody.open(packet) ?: return // tanda tangan tidak sah: buang, jangan teruskan
        if (opened.publicKey.contentEquals(identity.publicKey)) return
        val key = DedupeKey.publicKey(packet.msgId, opened.publicKey)
        when (packet.type) {
            PacketType.PUBLIC_HELLO -> {
                linkPeers[linkId] = packet.senderId
                store.peerSeen(
                    packet.senderId, PublicBodies.readHello(opened.payload).ifBlank { null },
                    connected = true, publicKey = opened.publicKey,
                )
            }
            PacketType.SOS_PUBLIC -> onSos(linkId, packet, opened, key)
            PacketType.SOS_CANCEL -> onSosCancel(linkId, packet, opened, key)
            PacketType.SOS_ACK -> {
                if (!foreignSeen.markNew(key)) return
                relayLimited(packet.copy(ttl = packet.ttl - 1), linkId)
                val acked = PublicBodies.readMsgRef(opened.payload) ?: return
                store.addSosAck(acked, IdentityKeys.fingerprint(opened.publicKey))
            }
            PacketType.GROUP_INVITE -> onInvite(linkId, packet, opened, key)
            else -> Unit
        }
    }

    private fun onSos(linkId: String, packet: Packet, opened: SignedBody.Opened, key: Long) {
        val now = System.currentTimeMillis()
        if (!SosRules.isFresh(packet.timestamp, now)) return
        val first = !vault.hasSeen(key)
        if (first) {
            // Banjir dari satu key dibatasi 1 SOS/10 detik, dan maksimal 20 SOS baru per menit total.
            // Yang tertahan tidak dicatat, jadi masih diterima saat pengirim mengulang.
            if (!sosPerSender.allow(IdentityKeys.fingerprint(opened.publicKey), now) || !sosGlobal.allow("sos", now)) return
            vault.markSeen(key)
            vault.keep(packet)
            relay(packet.copy(ttl = packet.ttl - 1), linkId)
        }
        sendSosAck(packet.msgId, first)
        if (!first) return
        if (isCancelled(packet.msgId, opened.publicKey) || vault.isDismissed(packet.msgId)) return
        val alert = toAlert(packet, opened) ?: return
        if (store.addIncomingSos(alert)) alerts.sosReceived(alert)
    }

    private fun sendSosAck(msgId: Long, first: Boolean) {
        if (!first && !sosAckBudget.take(msgId)) return
        try {
            // ttl pendek: setiap penerima mengirim ack, jadi ack ber-ttl penuh membanjiri mesh
            // (jumlah penerima × jumlah HP). Pengirim cukup tahu penerima dalam beberapa hop.
            val ack = SignedBody.sign(
                identity, PacketType.SOS_ACK, SOS_ACK_TTL, localId, System.currentTimeMillis(), PublicBodies.msgRef(msgId),
            )
            foreignSeen.markNew(DedupeKey.publicKey(ack.msgId, identity.publicKey))
            broadcast(ack, except = null)
        } catch (e: Exception) {
            Log.w(TAG, "Ack SOS gagal", e)
        }
    }

    private fun onSosCancel(linkId: String, packet: Packet, opened: SignedBody.Opened, key: Long) {
        if (!SosRules.isFresh(packet.timestamp, System.currentTimeMillis())) return
        if (!vault.markSeen(key)) return
        val target = PublicBodies.readMsgRef(opened.payload) ?: return
        vault.keep(packet)
        relay(packet.copy(ttl = packet.ttl - 1), linkId)
        // Hanya key yang sama dengan pengirim SOS yang boleh membatalkannya.
        val sos = vault.all().firstOrNull { it.packet.type == PacketType.SOS_PUBLIC && it.packet.msgId == target }
            ?: return // SOS belum sampai; pembatalan sudah tersimpan untuk nanti
        val sosKey = SignedBody.open(sos.packet)?.publicKey ?: return
        if (!sosKey.contentEquals(opened.publicKey)) return
        if (store.removeIncomingSos(target)) alerts.sosCancelled(target)
    }

    private fun isCancelled(msgId: Long, sosKey: ByteArray): Boolean =
        vault.all().any { s ->
            s.packet.type == PacketType.SOS_CANCEL && SignedBody.open(s.packet)?.let {
                it.publicKey.contentEquals(sosKey) && PublicBodies.readMsgRef(it.payload) == msgId
            } == true
        }

    private fun toAlert(packet: Packet, opened: SignedBody.Opened): SosAlert? {
        val sos = PublicBodies.readSos(opened.payload) ?: return null
        return SosAlert(
            msgId = packet.msgId,
            senderId = packet.senderId,
            fingerprint = IdentityKeys.fingerprint(opened.publicKey),
            senderName = sos.name.ifBlank { DEFAULT_NAME },
            timestamp = packet.timestamp,
            battery = sos.battery.takeIf { it != PublicBodies.BATTERY_UNKNOWN },
        )
    }

    private fun onInvite(linkId: String, packet: Packet, opened: SignedBody.Opened, key: Long) {
        if (!foreignSeen.markNew(key)) return
        val recipient = PublicBodies.inviteRecipient(opened.payload) ?: return
        if (recipient != localId) {
            relayLimited(packet.copy(ttl = packet.ttl - 1), linkId)
            return
        }
        val code = PublicBodies.openInvite(identity, opened.publicKey, opened.payload) ?: return
        val group = (GroupInvite.decode(code) as? GroupInvite.Result.Valid)?.group ?: return
        if (groups.get(group.id) != null) return // sudah anggota
        val fromName = store.nameOf(packet.senderId) ?: DEFAULT_NAME
        val invite = PendingInvite(
            msgId = packet.msgId,
            fromId = packet.senderId,
            fromName = fromName,
            fromFingerprint = IdentityKeys.fingerprint(opened.publicKey),
            group = group,
            code = PublicBodies.confirmCode(opened.publicKey, identity.publicKey, group.id),
        )
        if (store.addInvite(invite)) alerts.inviteReceived(invite)
    }

    companion object {
        /**
         * Buat SOS kita, simpan ke [vault], dan tandai aktif di [store]. Bisa dipanggil tanpa engine
         * (mis. Bluetooth belum diizinkan): engine yang hidup nanti melanjutkan dari vault.
         */
        fun createSos(context: Context, identity: Identity, profile: ProfileStore, vault: SosVault, store: MeshStore): Packet? {
            val now = System.currentTimeMillis()
            val payload = PublicBodies.sos(profile.displayName ?: DEFAULT_NAME, batteryPercent(context))
            val packet = try {
                SignedBody.sign(identity, PacketType.SOS_PUBLIC, Packet.DEFAULT_TTL, profile.deviceId, now, payload)
            } catch (e: Exception) {
                Log.e(TAG, "SOS tidak bisa dibuat", e)
                return null
            }
            vault.markSeen(DedupeKey.publicKey(packet.msgId, identity.publicKey))
            vault.keep(packet)
            store.setOutgoingSos(OutgoingSos(packet.msgId, now))
            return packet
        }

        /** Buat dan simpan pembatalan untuk SOS kita yang aktif. */
        fun createCancel(identity: Identity, profile: ProfileStore, vault: SosVault, store: MeshStore): Packet? {
            val out = store.outgoingSos() ?: return null
            store.setOutgoingSos(null)
            val packet = try {
                SignedBody.sign(
                    identity, PacketType.SOS_CANCEL, Packet.DEFAULT_TTL, profile.deviceId, System.currentTimeMillis(),
                    PublicBodies.msgRef(out.msgId),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Pembatalan SOS tidak bisa dibuat", e)
                return null
            }
            vault.markSeen(DedupeKey.publicKey(packet.msgId, identity.publicKey))
            vault.keep(packet)
            return packet
        }

        private fun batteryPercent(context: Context): Int = try {
            context.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: PublicBodies.BATTERY_UNKNOWN
        } catch (e: RuntimeException) {
            PublicBodies.BATTERY_UNKNOWN
        }

        private const val TAG = "MeshEngine"
        private const val DEFAULT_NAME = "Tanpa nama"
        private const val RETRY_DELAY_MS = 3_000L
        private const val MAX_ATTEMPTS = 4
        private const val SOS_FAST_MS = 4_000L
        private const val SOS_SLOW_MS = 30_000L
        /** 30 × 4 detik = 2 menit pengulangan cepat. */
        private const val SOS_FAST_ATTEMPTS = 30
        private const val CANCEL_ATTEMPTS = 5
        private const val POLL_RETRY_MS = 5_000L
        private const val POLL_MAX_ATTEMPTS = 6
        private const val RELAY_JITTER_MIN_MS = 10L
        private const val RELAY_JITTER_MAX_MS = 150L
        private const val SOS_ACK_TTL = 3
        private const val INVITE_TTL = 2
    }
}
