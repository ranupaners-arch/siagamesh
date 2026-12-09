package dev.kukerjain.siagamesh.mesh

import android.os.Handler
import android.os.Looper

enum class MeshStatus {
    STOPPED,
    NO_PERMISSION,
    BLUETOOTH_OFF,
    /** Android 11 ke bawah: sakelar Lokasi mati, sistem tidak memberi hasil scan BLE. */
    LOCATION_OFF,
    UNSUPPORTED,
    RUNNING,
}

enum class MessageState { SENDING, DELIVERED, FAILED, RECEIVED }

data class Peer(
    val id: String,
    val name: String?,
    val lastSeen: Long,
    val connected: Boolean,
    /** Grup yang terbukti diikuti peer ini (hello/chat berhasil didekripsi). */
    val groups: Set<String> = emptySet(),
    /** Public key dari hello publik bertanda tangan; dibutuhkan untuk mengundang ke grup. */
    val publicKey: ByteArray? = null,
)

/** Undangan grup yang masuk dan menunggu jawaban pengguna. */
data class PendingInvite(
    val msgId: Long,
    val fromId: String,
    val fromName: String,
    val fromFingerprint: String,
    val group: dev.kukerjain.siagamesh.group.Group,
    val code: String,
)

data class ChatMessage(
    val groupId: String,
    val msgId: Long,
    val senderId: String,
    val senderName: String,
    val text: String,
    val timestamp: Long,
    val mine: Boolean,
    val state: MessageState,
)

/**
 * Keadaan mesh yang dilihat UI: status, peer, SOS, undangan, dan riwayat chat per grup.
 * Riwayat chat hanya di memori; SOS yang harus bertahan disimpan [SosVault].
 * Aman dipanggil dari thread mana pun; listener selalu dipanggil lewat [dispatch].
 */
class MeshStore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatch: (Runnable) -> Unit = { mainHandler.post(it) },
) {
    fun interface Listener {
        fun onMeshChanged()
    }

    private val lock = Any()
    private val peerMap = LinkedHashMap<String, Peer>()
    private val messageList = ArrayList<ChatMessage>()
    private val incomingSos = ArrayList<SosAlert>()
    private var outgoingSos: OutgoingSos? = null
    private val invites = ArrayList<PendingInvite>()
    private val polls = HashMap<String, Poll>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    @Volatile
    var status: MeshStatus = MeshStatus.STOPPED
        private set

    fun addListener(l: Listener) { listeners.addIfAbsent(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    /**
     * false bila HP ini tidak bisa memancarkan iklan BLE (sebagian HP murah). HP lain tidak bisa
     * menemukannya; ia hanya bisa menyambung ke HP lain yang memancar.
     */
    @Volatile
    var canAdvertise: Boolean = true
        private set

    fun setCanAdvertise(value: Boolean) {
        if (canAdvertise == value) return
        canAdvertise = value
        notifyChanged()
    }

    fun setStatus(value: MeshStatus) {
        if (status == value) return
        status = value
        if (value != MeshStatus.RUNNING) markAllDisconnected()
        notifyChanged()
    }

    fun peers(): List<Peer> = synchronized(lock) { peerMap.values.toList() }

    fun connectedCount(): Int = synchronized(lock) { peerMap.values.count { it.connected } }

    fun messages(groupId: String): List<ChatMessage> =
        synchronized(lock) { messageList.filter { it.groupId == groupId } }

    /** Peer yang terbukti anggota [groupId]. */
    fun members(groupId: String): List<Peer> =
        synchronized(lock) { peerMap.values.filter { groupId in it.groups } }

    /** Hapus riwayat chat dan keanggotaan peer untuk grup yang ditinggalkan. */
    fun clearGroup(groupId: String) {
        synchronized(lock) {
            messageList.removeAll { it.groupId == groupId }
            invites.removeAll { it.group.id == groupId }
            polls.remove(groupId)
            peerMap.replaceAll { _, p -> if (groupId in p.groups) p.copy(groups = p.groups - groupId) else p }
        }
        notifyChanged()
    }

    /**
     * Catat peer terlihat / terhubung. Nama lama dipertahankan bila [name] null.
     * [groupId] menandai peer sebagai anggota grup itu.
     */
    fun peerSeen(
        id: String,
        name: String? = null,
        connected: Boolean? = null,
        groupId: String? = null,
        publicKey: ByteArray? = null,
    ) {
        synchronized(lock) {
            val old = peerMap[id]
            peerMap[id] = Peer(
                id = id,
                name = name ?: old?.name,
                lastSeen = clock(),
                connected = connected ?: old?.connected ?: false,
                groups = if (groupId != null) (old?.groups ?: emptySet()) + groupId else old?.groups ?: emptySet(),
                publicKey = publicKey ?: old?.publicKey,
            )
        }
        notifyChanged()
    }

    /** Tetangga langsung yang sudah mengirim hello publik: bisa diundang ke grup. */
    fun nearby(): List<Peer> =
        synchronized(lock) { peerMap.values.filter { it.connected && it.publicKey != null } }

    fun peer(id: String): Peer? = synchronized(lock) { peerMap[id] }

    fun peerDisconnected(id: String) {
        synchronized(lock) {
            peerMap[id]?.let { peerMap[id] = it.copy(connected = false) }
        }
        notifyChanged()
    }

    fun nameOf(id: String): String? = synchronized(lock) { peerMap[id]?.name }

    fun addMessage(message: ChatMessage) {
        synchronized(lock) {
            if (messageList.any { it.groupId == message.groupId && it.msgId == message.msgId && it.senderId == message.senderId }) return
            messageList.add(message)
            // Batas per grup, supaya grup ramai tidak menghapus riwayat grup lain.
            if (messageList.count { it.groupId == message.groupId } > MAX_MESSAGES) {
                messageList.removeAt(messageList.indexOfFirst { it.groupId == message.groupId })
            }
        }
        notifyChanged()
    }

    fun setMessageState(groupId: String, msgId: Long, state: MessageState) {
        var changed = false
        synchronized(lock) {
            val i = messageList.indexOfFirst { it.groupId == groupId && it.msgId == msgId && it.mine }
            if (i >= 0 && messageList[i].state != state) {
                messageList[i] = messageList[i].copy(state = state)
                changed = true
            }
        }
        if (changed) notifyChanged()
    }

    // ---- SOS ----

    /** SOS masuk yang belum dimatikan dan belum dibatalkan, terbaru lebih dulu. */
    fun incomingSos(): List<SosAlert> =
        synchronized(lock) { incomingSos.sortedByDescending { it.timestamp } }

    /** @return true bila SOS ini baru. */
    fun addIncomingSos(alert: SosAlert): Boolean {
        synchronized(lock) {
            if (incomingSos.any { it.msgId == alert.msgId }) return false
            incomingSos.add(alert)
        }
        notifyChanged()
        return true
    }

    /** Hapus SOS dari daftar aktif (dimatikan penerima, dibatalkan pengirim, atau kedaluwarsa). */
    fun removeIncomingSos(msgId: Long): Boolean {
        val removed = synchronized(lock) { incomingSos.removeAll { it.msgId == msgId } }
        if (removed) notifyChanged()
        return removed
    }

    fun outgoingSos(): OutgoingSos? = synchronized(lock) { outgoingSos }

    fun setOutgoingSos(sos: OutgoingSos?) {
        synchronized(lock) { outgoingSos = sos }
        notifyChanged()
    }

    /** Catat penerima SOS kita; [ackerKey] adalah sidik public key penerima. */
    fun addSosAck(msgId: Long, ackerKey: String) {
        var changed = false
        synchronized(lock) {
            val cur = outgoingSos
            if (cur != null && cur.msgId == msgId && ackerKey !in cur.ackers) {
                outgoingSos = cur.copy(ackers = cur.ackers + ackerKey)
                changed = true
            }
        }
        if (changed) notifyChanged()
    }

    // ---- Undangan ----

    fun invites(): List<PendingInvite> = synchronized(lock) { invites.toList() }

    fun addInvite(invite: PendingInvite): Boolean {
        synchronized(lock) {
            if (invites.any { it.msgId == invite.msgId || it.group.id == invite.group.id }) return false
            invites.add(invite)
        }
        notifyChanged()
        return true
    }

    fun removeInvite(msgId: Long) {
        val removed = synchronized(lock) { invites.removeAll { it.msgId == msgId } }
        if (removed) notifyChanged()
    }

    // ---- Absen ----

    fun poll(groupId: String): Poll? = synchronized(lock) { polls[groupId] }

    /** @return true bila poll ini baru dan menggantikan poll sebelumnya. */
    fun setPoll(poll: Poll): Boolean {
        synchronized(lock) {
            val cur = polls[poll.groupId]
            if (cur != null && (cur.pollId == poll.pollId || cur.startedAt >= poll.startedAt)) return false
            polls[poll.groupId] = poll
        }
        notifyChanged()
        return true
    }

    /** Catat jawaban peer untuk poll [pollId]; jawaban yang lebih baru menggantikan yang lama. */
    fun addPollReply(groupId: String, pollId: Long, peerId: String, reply: AbsenReply) {
        var changed = false
        synchronized(lock) {
            val cur = polls[groupId]
            if (cur != null && cur.pollId == pollId) {
                val old = cur.replies[peerId]
                if (old == null || reply.timestamp >= old.timestamp) {
                    polls[groupId] = cur.copy(replies = cur.replies + (peerId to reply))
                    changed = true
                }
            }
        }
        if (changed) notifyChanged()
    }

    fun setMyReply(groupId: String, pollId: Long, status: AbsenStatus, delivered: Boolean) {
        var changed = false
        synchronized(lock) {
            val cur = polls[groupId]
            if (cur != null && cur.pollId == pollId) {
                polls[groupId] = cur.copy(mine = status, mineDelivered = delivered)
                changed = true
            }
        }
        if (changed) notifyChanged()
    }

    private fun markAllDisconnected() {
        synchronized(lock) {
            peerMap.replaceAll { _, p -> p.copy(connected = false) }
        }
    }

    private fun notifyChanged() {
        if (listeners.isEmpty()) return
        dispatch(Runnable { listeners.forEach { it.onMeshChanged() } })
    }

    companion object {
        /** Per grup. */
        const val MAX_MESSAGES = 200
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
