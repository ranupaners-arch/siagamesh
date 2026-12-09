package dev.kukerjain.siagamesh.mesh

import java.security.MessageDigest

/**
 * Pembatas laju per kunci (token bucket). Dipakai untuk relay per koneksi supaya satu HP nakal
 * tidak bisa membanjiri mesh, dan untuk batas global SOS baru.
 */
class RateLimiter(private val capacity: Int, private val refillPerSecond: Double) {
    private class Bucket(var tokens: Double, var at: Long)

    private val buckets = LinkedHashMap<String, Bucket>()

    @Synchronized
    fun allow(key: String, now: Long): Boolean {
        val b = buckets.getOrPut(key) { Bucket(capacity.toDouble(), now) }
        val elapsed = (now - b.at).coerceAtLeast(0) / 1000.0
        b.tokens = minOf(capacity.toDouble(), b.tokens + elapsed * refillPerSecond)
        b.at = now
        if (buckets.size > MAX_KEYS) buckets.remove(buckets.keys.first())
        if (b.tokens < 1.0) return false
        b.tokens -= 1.0
        return true
    }

    private companion object {
        const val MAX_KEYS = 256
    }
}

/** Menghitung berapa kali sebuah msgId sudah dibalas ack, supaya duplikat tidak memicu banjir ack. */
class AckBudget(private val maxPerMsg: Int = 3, private val capacity: Int = 1024) {
    private val counts = object : LinkedHashMap<Long, Int>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Int>?) = size > capacity
    }

    /** @return true bila boleh mengirim ack lagi untuk [msgId]; lalu dihitung. */
    @Synchronized
    fun take(msgId: Long): Boolean {
        val n = counts[msgId] ?: 0
        if (n >= maxPerMsg) return false
        counts[msgId] = n + 1
        return true
    }
}

object DedupeKey {
    /**
     * Kunci dedupe paket publik: msgId digabung sidik public key pengirim. Orang lain tidak bisa
     * "memakai duluan" msgId milik SOS asli untuk membuatnya dibuang sebagai duplikat.
     */
    fun publicKey(msgId: Long, publicKey: ByteArray): Long {
        val d = MessageDigest.getInstance("SHA-256").digest(publicKey)
        var h = 0L
        for (i in 0 until 8) h = (h shl 8) or (d[i].toLong() and 0xff)
        return msgId xor h
    }
}
