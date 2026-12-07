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
)

data class ChatMessage(
    val msgId: Long,
    val senderId: String,
    val senderName: String,
    val text: String,
    val timestamp: Long,
    val mine: Boolean,
    val state: MessageState,
)

/**
 * Keadaan mesh yang dilihat UI: status, peer, dan riwayat chat (hanya di memori).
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

    fun messages(): List<ChatMessage> = synchronized(lock) { messageList.toList() }

    /** Catat peer terlihat / terhubung. Nama lama dipertahankan bila [name] null. */
    fun peerSeen(id: String, name: String? = null, connected: Boolean? = null) {
        synchronized(lock) {
            val old = peerMap[id]
            peerMap[id] = Peer(
                id = id,
                name = name ?: old?.name,
                lastSeen = clock(),
                connected = connected ?: old?.connected ?: false,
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
            if (messageList.any { it.msgId == message.msgId && it.senderId == message.senderId }) return
            messageList.add(message)
            if (messageList.size > MAX_MESSAGES) messageList.removeAt(0)
        }
        notifyChanged()
    }

    fun setMessageState(msgId: Long, state: MessageState) {
        var changed = false
        synchronized(lock) {
            val i = messageList.indexOfFirst { it.msgId == msgId && it.mine }
            if (i >= 0 && messageList[i].state != state) {
                messageList[i] = messageList[i].copy(state = state)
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
        const val MAX_MESSAGES = 200
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
