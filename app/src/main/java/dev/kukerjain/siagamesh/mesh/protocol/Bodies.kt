package dev.kukerjain.siagamesh.mesh.protocol

import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.mesh.AbsenStatus
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Pembuat dan pembaca body per jenis paket (plaintext, sebelum [PacketSealer.seal]). */
object Bodies {
    private val random = SecureRandom()

    fun newMsgId(): Long = random.nextLong()

    /** Body hello: [public key 65 byte][nama UTF-8]. */
    fun hello(senderId: String, groupId: String, publicKey: ByteArray, name: String, now: Long): Packet {
        require(IdentityKeys.isValidPublicKey(publicKey)) { "Public key tidak valid" }
        val body = publicKey + name.toByteArray(Charsets.UTF_8)
        return Packet(PacketType.HELLO, 0, newMsgId(), senderId, groupId, now, body)
    }

    data class HelloBody(val publicKey: ByteArray, val name: String)

    fun readHello(packet: Packet): HelloBody? {
        if (packet.body.size < IdentityKeys.PUBLIC_BYTES) return null
        val key = packet.body.copyOfRange(0, IdentityKeys.PUBLIC_BYTES)
        if (!IdentityKeys.isValidPublicKey(key)) return null
        val name = String(packet.body, IdentityKeys.PUBLIC_BYTES, packet.body.size - IdentityKeys.PUBLIC_BYTES, Charsets.UTF_8)
        return HelloBody(key, name)
    }

    /** Body chat: [panjang nama 1 byte][nama UTF-8][teks UTF-8]. */
    fun chat(senderId: String, groupId: String, name: String, text: String, now: Long, msgId: Long = newMsgId()): Packet {
        val n = name.toByteArray(Charsets.UTF_8)
        val t = text.toByteArray(Charsets.UTF_8)
        require(n.size <= 255) { "Nama terlalu panjang" }
        val body = ByteBuffer.allocate(1 + n.size + t.size).put(n.size.toByte()).put(n).put(t).array()
        return Packet(PacketType.CHAT, Packet.DEFAULT_TTL, msgId, senderId, groupId, now, body)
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
    fun ack(senderId: String, groupId: String, ackedMsgId: Long, now: Long): Packet =
        Packet(PacketType.ACK, 0, newMsgId(), senderId, groupId, now, ByteBuffer.allocate(8).putLong(ackedMsgId).array())

    fun readAck(packet: Packet): Long? =
        if (packet.body.size == 8) ByteBuffer.wrap(packet.body).getLong() else null

    fun sos(senderId: String, groupId: String, name: String, now: Long): Packet =
        Packet(PacketType.SOS, Packet.DEFAULT_TTL, newMsgId(), senderId, groupId, now, name.toByteArray(Charsets.UTF_8))

    fun readSos(packet: Packet): String = String(packet.body, Charsets.UTF_8)

    fun absen(senderId: String, groupId: String, ownerName: String, now: Long): Packet =
        Packet(PacketType.ABSEN, Packet.DEFAULT_TTL, newMsgId(), senderId, groupId, now, ownerName.toByteArray(Charsets.UTF_8))

    fun readAbsen(packet: Packet): String = String(packet.body, Charsets.UTF_8)

    fun absenReply(senderId: String, groupId: String, pollId: Long, status: AbsenStatus, now: Long): Packet {
        val body = ByteBuffer.allocate(9).putLong(pollId).put(status.code.toByte()).array()
        return Packet(PacketType.ABSEN_REPLY, Packet.DEFAULT_TTL, newMsgId(), senderId, groupId, now, body)
    }

    data class AbsenReplyBody(val pollId: Long, val status: AbsenStatus)

    fun readAbsenReply(packet: Packet): AbsenReplyBody? {
        if (packet.body.size != 9) return null
        val buf = ByteBuffer.wrap(packet.body)
        val pollId = buf.getLong()
        val status = AbsenStatus.fromCode(buf.get().toInt()) ?: return null
        return AbsenReplyBody(pollId, status)
    }

    /**
     * Batas karakter teks chat. Terburuk: nama 32 code point × 4 byte + 200 karakter × 4 byte
     * + 1 = 929 byte, ditambah overhead enkripsi 28 byte = 957, masih di bawah [Packet.MAX_BODY].
     */
    const val MAX_TEXT_CHARS = 200
}
