package dev.kukerjain.siagamesh.mesh

import android.os.Handler
import android.os.Looper

enum class MeshStatus { STOPPED, NO_PERMISSION, BLUETOOTH_OFF, UNSUPPORTED, RUNNING }

enum class MessageState { SENDING, DELIVERED, FAILED, RECEIVED }

data class Peer(
    val id: String,
    val name: String?,
    val lastSeen: Long,
    val connected: Boolean,
    /** Grup yang terbukti diikuti peer ini (hello/chat berhasil didekripsi). */
    val groups: Set<String> = emptySet(),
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
 * Keadaan mesh yang dilihat UI: status, peer, dan riwayat chat per grup (hanya di memori).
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
    private val outgoingSos = HashMap<String, OutgoingSos>()
    private val polls = HashMap<String, Poll>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    @Volatile
    var status: MeshStatus = MeshStatus.STOPPED
        private set

    fun addListener(l: Listener) { listeners.addIfAbsent(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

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
            incomingSos.removeAll { it.groupId == groupId }
            outgoingSos.remove(groupId)
            polls.remove(groupId)
            peerMap.replaceAll { _, p -> if (groupId in p.groups) p.copy(groups = p.groups - groupId) else p }
        }
        notifyChanged()
    }

    /**
     * Catat peer terlihat / terhubung. Nama lama dipertahankan bila [name] null.
     * [groupId] menandai peer sebagai anggota grup itu.
     */
    fun peerSeen(id: String, name: String? = null, connected: Boolean? = null, groupId: String? = null) {
        synchronized(lock) {
            val old = peerMap[id]
            peerMap[id] = Peer(
                id = id,
                name = name ?: old?.name,
                lastSeen = clock(),
                connected = connected ?: old?.connected ?: false,
                groups = if (groupId != null) (old?.groups ?: emptySet()) + groupId else old?.groups ?: emptySet(),
            )
        }
        notifyChanged()
    }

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

    /** SOS masuk yang belum dimatikan, terbaru lebih dulu. */
    fun incomingSos(): List<SosAlert> =
        synchronized(lock) { incomingSos.sortedByDescending { it.timestamp } }

    fun addIncomingSos(alert: SosAlert) {
        synchronized(lock) {
            if (incomingSos.any { it.groupId == alert.groupId && it.msgId == alert.msgId }) return
            incomingSos.add(alert)
        }
        notifyChanged()
    }

    fun dismissSos(groupId: String, msgId: Long) {
        val removed = synchronized(lock) { incomingSos.removeAll { it.groupId == groupId && it.msgId == msgId } }
        if (removed) notifyChanged()
    }

    fun outgoingSos(groupId: String): OutgoingSos? = synchronized(lock) { outgoingSos[groupId] }

    fun setOutgoingSos(sos: OutgoingSos) {
        synchronized(lock) { outgoingSos[sos.groupId] = sos }
        notifyChanged()
    }

    fun addSosAck(groupId: String, msgId: Long, peerId: String) {
        var changed = false
        synchronized(lock) {
            val cur = outgoingSos[groupId]
            if (cur != null && cur.msgId == msgId && peerId !in cur.ackers) {
                outgoingSos[groupId] = cur.copy(ackers = cur.ackers + peerId)
                changed = true
            }
        }
        if (changed) notifyChanged()
    }

    /** Berhenti mengulang SOS [msgId]; riwayat jumlah penerima tetap terlihat. */
    fun endOutgoingSos(groupId: String, msgId: Long) {
        var changed = false
        synchronized(lock) {
            val cur = outgoingSos[groupId]
            if (cur != null && cur.msgId == msgId && cur.active) {
                outgoingSos[groupId] = cur.copy(active = false)
                changed = true
            }
        }
        if (changed) notifyChanged()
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
