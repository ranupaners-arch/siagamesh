package dev.kukerjain.siagamesh.mesh.protocol

import java.nio.ByteBuffer

/** Jenis paket. Nilai [code] dikirim di kabel, jangan diubah urutannya. */
enum class PacketType(val code: Int) {
    HELLO(1),
    CHAT(2),
    ACK(3);

    companion object {
        fun fromCode(code: Int): PacketType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Paket mesh. Header tetap [HEADER_SIZE] byte lalu body.
 * Body belum dienkripsi di fase 1; AES-GCM channel key masuk di fase grup.
 */
data class Packet(
    val type: PacketType,
    val ttl: Int,
    val msgId: Long,
    /** ID perangkat pengirim asli (hex 16 karakter, lihat DeviceId). */
    val senderId: String,
    val timestamp: Long,
    val body: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is Packet && type == other.type && ttl == other.ttl && msgId == other.msgId &&
            senderId == other.senderId && timestamp == other.timestamp && body.contentEquals(other.body)

    override fun hashCode(): Int {
        var h = type.hashCode()
        h = 31 * h + ttl
        h = 31 * h + msgId.hashCode()
        h = 31 * h + senderId.hashCode()
        h = 31 * h + timestamp.hashCode()
        h = 31 * h + body.contentHashCode()
        return h
    }

    companion object {
        const val VERSION = 1
        const val ID_BYTES = 8
        const val HEADER_SIZE = 1 + 1 + 1 + 8 + ID_BYTES + 8 + 2
        const val MAX_BODY = 1024
        const val DEFAULT_TTL = 1
    }
}

object PacketCodec {

    fun encode(packet: Packet): ByteArray {
        require(packet.body.size <= Packet.MAX_BODY) { "Body terlalu besar: ${packet.body.size}" }
        require(packet.ttl in 0..255) { "ttl di luar jangkauan" }
        val buf = ByteBuffer.allocate(Packet.HEADER_SIZE + packet.body.size)
        buf.put(Packet.VERSION.toByte())
        buf.put(packet.type.code.toByte())
        buf.put(packet.ttl.toByte())
        buf.putLong(packet.msgId)
        buf.put(hexToBytes(packet.senderId))
        buf.putLong(packet.timestamp)
        buf.putShort(packet.body.size.toShort())
        buf.put(packet.body)
        return buf.array()
    }

    /** @return paket, atau null bila bytes bukan paket valid yang utuh. */
    fun decode(bytes: ByteArray): Packet? {
        if (bytes.size < Packet.HEADER_SIZE) return null
        val buf = ByteBuffer.wrap(bytes)
        if (buf.get().toInt() != Packet.VERSION) return null
        val type = PacketType.fromCode(buf.get().toInt() and 0xff) ?: return null
        val ttl = buf.get().toInt() and 0xff
        val msgId = buf.getLong()
        val sender = ByteArray(Packet.ID_BYTES).also(buf::get)
        val timestamp = buf.getLong()
        val bodyLen = buf.getShort().toInt() and 0xffff
        if (bodyLen > Packet.MAX_BODY || buf.remaining() != bodyLen) return null
        val body = ByteArray(bodyLen).also(buf::get)
        return Packet(type, ttl, msgId, bytesToHex(sender), timestamp, body)
    }

    /** Panjang total paket dari header di awal [bytes], atau null bila header belum lengkap / tidak valid. */
    fun frameLength(bytes: ByteArray, available: Int): Int? {
        if (available < Packet.HEADER_SIZE) return null
        if (bytes[0].toInt() != Packet.VERSION) return -1
        val bodyLen = ((bytes[Packet.HEADER_SIZE - 2].toInt() and 0xff) shl 8) or
            (bytes[Packet.HEADER_SIZE - 1].toInt() and 0xff)
        if (bodyLen > Packet.MAX_BODY) return -1
        return Packet.HEADER_SIZE + bodyLen
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length == Packet.ID_BYTES * 2) { "ID harus ${Packet.ID_BYTES * 2} karakter hex" }
        return ByteArray(Packet.ID_BYTES) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/**
 * Menyusun paket dari potongan byte yang datang berurutan lewat GATT.
 * Satu instance per koneksi. Bila stream rusak, byte di depan dibuang satu per satu
 * sampai ketemu awal paket yang valid, supaya tidak macet selamanya.
 */
class Reassembler {
    private val buffer = ByteArray(Packet.HEADER_SIZE + Packet.MAX_BODY)
    private var size = 0

    /** Masukkan [chunk]; kembalikan semua paket yang kini utuh. */
    fun feed(chunk: ByteArray): List<Packet> {
        val out = ArrayList<Packet>()
        for (b in chunk) {
            buffer[size++] = b
            drain(out)
        }
        return out
    }

    private fun drain(out: MutableList<Packet>) {
        while (size > 0) {
            if (buffer[0].toInt() != Packet.VERSION) { dropFirst(); continue }
            val frame = PacketCodec.frameLength(buffer, size) ?: return
            if (frame < 0) { dropFirst(); continue }
            if (size < frame) return
            val packet = PacketCodec.decode(buffer.copyOf(frame))
            if (packet == null) { dropFirst(); continue }
            out.add(packet)
            System.arraycopy(buffer, frame, buffer, 0, size - frame)
            size -= frame
        }
    }

    private fun dropFirst() {
        System.arraycopy(buffer, 1, buffer, 0, size - 1)
        size--
    }

    fun reset() {
        size = 0
    }
}

/** Memecah [data] jadi potongan ≤ [maxChunk] byte. */
fun fragment(data: ByteArray, maxChunk: Int): List<ByteArray> {
    require(maxChunk > 0)
    if (data.size <= maxChunk) return listOf(data)
    return (data.indices step maxChunk).map { data.copyOfRange(it, minOf(it + maxChunk, data.size)) }
}

/** Cache msgId terbatas (LRU) untuk dedupe paket. */
class SeenCache(private val capacity: Int = 512) {
    private val map = object : LinkedHashMap<Long, Boolean>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > capacity
    }

    /** @return true bila [msgId] baru (belum pernah dilihat), lalu mencatatnya. */
    @Synchronized
    fun markNew(msgId: Long): Boolean = map.put(msgId, true) == null
}
