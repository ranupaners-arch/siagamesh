package dev.kukerjain.siagamesh.mesh

/** SOS yang diterima dari anggota lain. Tampil sebagai alarm sampai dimatikan. */
data class SosAlert(
    val groupId: String,
    val msgId: Long,
    val senderId: String,
    val senderName: String,
    val timestamp: Long,
)

/** SOS yang kita kirim. [ackers] adalah peer yang sudah mengonfirmasi menerima. */
data class OutgoingSos(
    val groupId: String,
    val msgId: Long,
    val startedAt: Long,
    /** Masih diulang tiap beberapa detik. */
    val active: Boolean,
    val ackers: Set<String> = emptySet(),
)

/** Membatasi frekuensi per kunci, mis. satu SOS baru per pengirim per 10 detik. */
class SosLimiter(private val minIntervalMs: Long = DEFAULT_INTERVAL_MS) {
    private val last = HashMap<String, Long>()

    /** @return true bila [key] boleh lewat sekarang; waktu hanya dicatat bila lolos. */
    @Synchronized
    fun allow(key: String, now: Long): Boolean {
        val prev = last[key]
        if (prev != null && now - prev < minIntervalMs && now >= prev) return false
        last[key] = now
        return true
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 10_000L
    }
}
