package dev.kukerjain.siagamesh.mesh

import dev.kukerjain.siagamesh.crypto.Base64Url
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.storage.KeyValueStorage

/**
 * Penyimpanan SOS yang bertahan walau app dimatikan sistem atau HP restart.
 *
 * - Paket SOS dan pembatalannya (sudah diverifikasi) disimpan [SosRules.KEEP_MS] lalu diteruskan
 *   ke setiap HP baru yang ditemui: orang yang berjalan ikut membawa SOS ("simpan-teruskan").
 * - msgId yang sudah pernah diproses dicatat, supaya paket lama yang diputar ulang setelah
 *   restart tidak membunyikan alarm lagi.
 * - SOS yang sudah dimatikan pengguna dicatat, supaya tidak muncul lagi saat dibawa HP lain.
 *
 * Satu instance per proses (lihat SiagaMeshApp), dipakai engine dan UI.
 */
class SosVault(private val storage: KeyValueStorage, private val clock: () -> Long = System::currentTimeMillis) {

    class Stored(val packet: Packet, val receivedAt: Long)

    private val packets = ArrayList<Stored>()
    private val seen = LinkedHashMap<Long, Long>()
    private val dismissed = LinkedHashMap<Long, Long>()
    private var loaded = false

    /** @return true bila [msgId] belum pernah diproses; lalu dicatat. */
    @Synchronized
    fun markSeen(msgId: Long): Boolean {
        load()
        if (seen.containsKey(msgId)) return false
        seen[msgId] = clock()
        trim(seen, MAX_SEEN)
        saveSeen()
        return true
    }

    @Synchronized
    fun hasSeen(msgId: Long): Boolean {
        load()
        return seen.containsKey(msgId)
    }

    @Synchronized
    fun keep(packet: Packet) {
        load()
        prune()
        if (packets.any { it.packet.msgId == packet.msgId }) return
        packets.add(Stored(packet, clock()))
        while (packets.size > MAX_PACKETS) packets.removeAt(0)
        savePackets()
    }

    /** Paket yang masih layak diteruskan, urut sesuai waktu diterima (SOS sebelum pembatalannya). */
    @Synchronized
    fun forwardable(): List<Packet> {
        load()
        if (prune()) savePackets()
        return packets.map { it.packet }
    }

    @Synchronized
    fun all(): List<Stored> {
        load()
        if (prune()) savePackets()
        return packets.toList()
    }

    @Synchronized
    fun dismiss(msgId: Long) {
        load()
        dismissed[msgId] = clock()
        trim(dismissed, MAX_SEEN)
        saveDismissed()
    }

    @Synchronized
    fun isDismissed(msgId: Long): Boolean {
        load()
        return dismissed.containsKey(msgId)
    }

    /** Buang paket kedaluwarsa. @return true bila ada yang dibuang. */
    private fun prune(): Boolean {
        val now = clock()
        val before = packets.size
        packets.removeAll { now - it.receivedAt > SosRules.KEEP_MS || now < it.receivedAt - SosRules.CLOCK_SKEW_MS }
        val cutoff = now - SosRules.KEEP_MS - SosRules.CLOCK_SKEW_MS
        seen.entries.removeAll { it.value < cutoff }
        dismissed.entries.removeAll { it.value < cutoff }
        return packets.size != before
    }

    private fun trim(map: LinkedHashMap<Long, Long>, max: Int) {
        while (map.size > max) map.remove(map.keys.first())
    }

    // ---- simpan ----

    private fun load() {
        if (loaded) return
        loaded = true
        storage.getString(KEY_PACKETS)?.split('\n')?.forEach { line ->
            val parts = line.split(',')
            if (parts.size != 2) return@forEach
            val at = parts[0].toLongOrNull() ?: return@forEach
            val bytes = Base64Url.decode(parts[1]) ?: return@forEach
            val packet = PacketCodec.decode(bytes) ?: return@forEach
            packets.add(Stored(packet, at))
        }
        readMap(KEY_SEEN, seen)
        readMap(KEY_DISMISSED, dismissed)
        prune()
    }

    private fun readMap(key: String, into: LinkedHashMap<Long, Long>) {
        storage.getString(key)?.split(',')?.forEach { entry ->
            val kv = entry.split(':')
            if (kv.size != 2) return@forEach
            val id = kv[0].toLongOrNull() ?: return@forEach
            val at = kv[1].toLongOrNull() ?: return@forEach
            into[id] = at
        }
    }

    private fun savePackets() {
        storage.putString(
            KEY_PACKETS,
            packets.joinToString("\n") { "${it.receivedAt},${Base64Url.encode(PacketCodec.encode(it.packet))}" },
        )
    }

    private fun saveSeen() = storage.putString(KEY_SEEN, seen.entries.joinToString(",") { "${it.key}:${it.value}" })

    private fun saveDismissed() =
        storage.putString(KEY_DISMISSED, dismissed.entries.joinToString(",") { "${it.key}:${it.value}" })

    companion object {
        const val MAX_PACKETS = 64
        const val MAX_SEEN = 2000
        private const val KEY_PACKETS = "sos_packets"
        private const val KEY_SEEN = "sos_seen"
        private const val KEY_DISMISSED = "sos_dismissed"
    }
}
