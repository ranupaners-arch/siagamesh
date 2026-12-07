package dev.kukerjain.siagamesh.mesh.protocol

import java.nio.ByteBuffer
import java.security.SecureRandom

/** Pembuat dan pembaca body per jenis paket. */
object Bodies {
    private val random = SecureRandom()

    fun newMsgId(): Long = random.nextLong()

    fun hello(senderId: String, name: String, now: Long): Packet =
        Packet(PacketType.HELLO, 0, newMsgId(), senderId, now, name.toByteArray(Charsets.UTF_8))

    fun readHello(packet: Packet): String = String(packet.body, Charsets.UTF_8)

    /** Body chat: [panjang nama 1 byte][nama UTF-8][teks UTF-8]. */
    fun chat(senderId: String, name: String, text: String, now: Long, msgId: Long = newMsgId()): Packet {
        val n = name.toByteArray(Charsets.UTF_8)
        val t = text.toByteArray(Charsets.UTF_8)
        require(n.size <= 255 && 1 + n.size + t.size <= Packet.MAX_BODY) { "Pesan terlalu panjang" }
        val body = ByteBuffer.allocate(1 + n.size + t.size).put(n.size.toByte()).put(n).put(t).array()
        return Packet(PacketType.CHAT, Packet.DEFAULT_TTL, msgId, senderId, now, body)
    }

    data class ChatBody(val name: String, val text: String)

    fun readChat(packet: Packet): ChatBody? {
        val b = packet.body
        if (b.isEmpty()) return null
        val nameLen = b[0].toInt() and 0xff
        if (1 + nameLen > b.size) return null
        return ChatBody(
            String(b, 1, nameLen, Charsets.UTF_8),
            String(b, 1 + nameLen, b.size - 1 - nameLen, Charsets.UTF_8),
        )
    }

    /** Ack membawa msgId pesan yang dikonfirmasi. */
    fun ack(senderId: String, ackedMsgId: Long, now: Long): Packet =
        Packet(PacketType.ACK, 0, newMsgId(), senderId, now, ByteBuffer.allocate(8).putLong(ackedMsgId).array())

    fun readAck(packet: Packet): Long? =
        if (packet.body.size == 8) ByteBuffer.wrap(packet.body).getLong() else null

    /**
     * Batas karakter teks chat. Terburuk: nama 32 code point × 4 byte + 200 karakter × 4 byte
     * + 1 = 929 byte, masih di bawah [Packet.MAX_BODY].
     */
    const val MAX_TEXT_CHARS = 200
}
