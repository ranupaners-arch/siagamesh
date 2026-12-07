package dev.kukerjain.siagamesh.mesh

enum class AbsenStatus(val code: Int) {
    SAFE(1),
    NEED_HELP(2);

    companion object {
        fun fromCode(code: Int): AbsenStatus? = entries.firstOrNull { it.code == code }
    }
}

data class AbsenReply(val status: AbsenStatus, val timestamp: Long)

/**
 * Satu poll absen dalam satu grup. [pollId] adalah msgId paket poll.
 * Dipakai di sisi ketua (lihat [replies]) maupun anggota (lihat [mine]).
 */
data class Poll(
    val groupId: String,
    val pollId: Long,
    val ownerId: String,
    val ownerName: String,
    val startedAt: Long,
    /** Jawaban per peer. Hanya terisi di HP ketua. */
    val replies: Map<String, AbsenReply> = emptyMap(),
    /** Jawaban HP ini (anggota). */
    val mine: AbsenStatus? = null,
    /** Jawaban [mine] sudah dikonfirmasi diterima ketua. */
    val mineDelivered: Boolean = false,
)

/** Hitungan absen untuk layar ketua. */
data class AbsenSummary(
    val safe: List<String>,
    val needHelp: List<String>,
    val pending: List<String>,
) {
    companion object {
        /**
         * [memberIds] adalah anggota yang terlihat di grup (tanpa ketua sendiri). Peer yang menjawab
         * tapi belum pernah terlihat lewat hello tetap dihitung sebagai anggota.
         */
        fun compute(memberIds: Collection<String>, replies: Map<String, AbsenReply>): AbsenSummary {
            val all = (memberIds + replies.keys).toCollection(LinkedHashSet())
            val safe = ArrayList<String>()
            val need = ArrayList<String>()
            val pending = ArrayList<String>()
            for (id in all) {
                when (replies[id]?.status) {
                    AbsenStatus.SAFE -> safe.add(id)
                    AbsenStatus.NEED_HELP -> need.add(id)
                    null -> pending.add(id)
                }
            }
            return AbsenSummary(safe, need, pending)
        }
    }
}
