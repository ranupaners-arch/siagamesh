package dev.kukerjain.siagamesh.mesh

/** SOS publik yang diterima. Tampil sebagai alarm sampai dimatikan atau dibatalkan pengirim. */
data class SosAlert(
    val msgId: Long,
    val senderId: String,
    /** Sidik public key pengirim, untuk membedakan dua orang bernama sama. */
    val fingerprint: String,
    val senderName: String,
    /** Waktu menurut jam HP pengirim. */
    val timestamp: Long,
    /** Persen baterai pengirim saat SOS dibuat, atau null bila tidak diketahui. */
    val battery: Int?,
)

/** SOS yang kita kirim. [ackers] adalah sidik key HP yang sudah mengonfirmasi menerima. */
data class OutgoingSos(
    val msgId: Long,
    val startedAt: Long,
    val ackers: Set<String> = emptySet(),
)

/** Batas waktu SOS: dipakai pengirim, perantara, dan penerima. */
object SosRules {
    /** SOS disimpan dan diteruskan selama ini (sama dengan Covatom). */
    const val KEEP_MS = 6 * 60 * 60_000L
    /** Toleransi selisih jam antar-HP tanpa sinyal. */
    const val CLOCK_SKEW_MS = 60 * 60_000L

    /**
     * Terima SOS hanya bila waktunya masuk akal menurut jam HP ini. Membatasi pemutaran ulang
     * paket lama; dedupe tersimpan ([SosVault]) menangani pemutaran ulang di dalam jendela ini.
     */
    fun isFresh(timestamp: Long, now: Long): Boolean =
        timestamp <= now + CLOCK_SKEW_MS && timestamp >= now - KEEP_MS - CLOCK_SKEW_MS
}

/** Membatasi frekuensi per kunci, mis. satu SOS baru per pengirim per 10 detik. */
class SosLimiter(private val minIntervalMs: Long = DEFAULT_INTERVAL_MS) {
    private val last = LinkedHashMap<String, Long>()

    /** @return true bila [key] boleh lewat sekarang; waktu hanya dicatat bila lolos. */
    @Synchronized
    fun allow(key: String, now: Long): Boolean {
        val prev = last[key]
        if (prev != null && now - prev < minIntervalMs && now >= prev) return false
        last[key] = now
        if (last.size > MAX_KEYS) last.keys.take(last.size - MAX_KEYS).forEach(last::remove)
        return true
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 10_000L
        private const val MAX_KEYS = 1000
    }
}
