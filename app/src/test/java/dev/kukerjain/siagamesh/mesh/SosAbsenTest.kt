package dev.kukerjain.siagamesh.mesh

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.mesh.protocol.PacketSealer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SosAbsenTest {
    private val sender = "a1b2c3d4e5f60718"
    private val group = "0f1e2d3c4b5a6978"

    // ---- paket ----

    @Test
    fun `paket absen melewati enkripsi dan codec`() {
        val key = GroupCrypto.newKey()
        val plain = Bodies.absen(sender, group, "Pak RT", 2L)
        val wire = PacketCodec.decode(PacketCodec.encode(PacketSealer.seal(plain, key)))!!
        assertEquals(plain, PacketSealer.open(wire, key))
        assertEquals("Pak RT", Bodies.readAbsen(plain))
        assertEquals(Packet.DEFAULT_TTL, plain.ttl)
    }

    @Test
    fun `jawaban absen terbaca kembali dan body rusak ditolak`() {
        val p = Bodies.absenReply(sender, group, 1234L, AbsenStatus.NEED_HELP, 1L)
        assertEquals(Bodies.AbsenReplyBody(1234L, AbsenStatus.NEED_HELP), Bodies.readAbsenReply(p))
        assertNull(Bodies.readAbsenReply(p.copy(body = ByteArray(8))))
        assertNull(Bodies.readAbsenReply(p.copy(body = p.body.copyOf().also { it[8] = 9 })))
    }

    // ---- limiter ----

    @Test
    fun `limiter menahan kunci yang sama dalam interval`() {
        val l = SosLimiter(minIntervalMs = 10_000)
        assertTrue(l.allow("a", 1_000))
        assertFalse(l.allow("a", 5_000))
        assertTrue(l.allow("b", 5_000))
        assertTrue(l.allow("a", 11_000))
    }

    @Test
    fun `limiter yang ditolak tidak memperpanjang penahanan`() {
        val l = SosLimiter(minIntervalMs = 10_000)
        assertTrue(l.allow("a", 0))
        assertFalse(l.allow("a", 9_000))
        assertTrue(l.allow("a", 10_000)) // dihitung dari yang lolos terakhir
    }

    @Test
    fun `limiter tidak macet bila jam mundur`() {
        val l = SosLimiter(minIntervalMs = 10_000)
        assertTrue(l.allow("a", 100_000))
        assertTrue(l.allow("a", 50_000))
    }

    // ---- ringkasan absen ----

    private fun reply(s: AbsenStatus) = AbsenReply(s, 1L)

    @Test
    fun `ringkasan memisahkan aman butuh bantuan dan belum jawab`() {
        val s = AbsenSummary.compute(
            listOf("a", "b", "c", "d"),
            mapOf("a" to reply(AbsenStatus.SAFE), "b" to reply(AbsenStatus.NEED_HELP)),
        )
        assertEquals(listOf("a"), s.safe)
        assertEquals(listOf("b"), s.needHelp)
        assertEquals(listOf("c", "d"), s.pending)
    }

    @Test
    fun `penjawab yang belum pernah terlihat tetap dihitung`() {
        val s = AbsenSummary.compute(listOf("a"), mapOf("z" to reply(AbsenStatus.SAFE)))
        assertEquals(listOf("z"), s.safe)
        assertEquals(listOf("a"), s.pending)
    }

    @Test
    fun `ringkasan kosong bila tidak ada anggota`() {
        val s = AbsenSummary.compute(emptyList(), emptyMap())
        assertTrue(s.safe.isEmpty() && s.needHelp.isEmpty() && s.pending.isEmpty())
    }

    // ---- store ----

    private val store = MeshStore(clock = { 1L }, dispatch = { it.run() })

    @Test
    fun `SOS masuk disimpan sekali dan bisa dihapus`() {
        val a = SosAlert(1L, "p1", "AAAA BBBB", "Sari", 100L, 50)
        val b = SosAlert(2L, "p2", "CCCC DDDD", "Budi", 200L, null)
        assertTrue(store.addIncomingSos(a))
        assertFalse(store.addIncomingSos(a))
        store.addIncomingSos(b)
        assertEquals(listOf(b, a), store.incomingSos()) // terbaru dulu
        assertTrue(store.removeIncomingSos(2L))
        assertFalse(store.removeIncomingSos(2L))
        assertEquals(listOf(a), store.incomingSos())
    }

    @Test
    fun `ack SOS dihitung per key dan hanya untuk SOS kita yang aktif`() {
        store.setOutgoingSos(OutgoingSos(7L, 1L))
        store.addSosAck(7L, "k1")
        store.addSosAck(7L, "k1")
        store.addSosAck(7L, "k2")
        store.addSosAck(8L, "k3") // SOS lain
        assertEquals(setOf("k1", "k2"), store.outgoingSos()!!.ackers)
        store.setOutgoingSos(null)
        store.addSosAck(7L, "k4") // setelah dibatalkan
        assertNull(store.outgoingSos())
    }

    @Test
    fun `aturan waktu SOS menolak paket terlalu tua atau dari masa depan`() {
        val now = 100L * 60 * 60_000L
        assertTrue(SosRules.isFresh(now, now))
        assertTrue(SosRules.isFresh(now - SosRules.KEEP_MS, now))
        assertTrue(SosRules.isFresh(now + SosRules.CLOCK_SKEW_MS, now))
        assertFalse(SosRules.isFresh(now + SosRules.CLOCK_SKEW_MS + 1, now))
        assertFalse(SosRules.isFresh(now - SosRules.KEEP_MS - SosRules.CLOCK_SKEW_MS - 1, now))
    }

    @Test
    fun `poll baru menggantikan lama tapi poll yang sama atau lebih tua tidak`() {
        assertTrue(store.setPoll(Poll("g1", 1L, "o", "Ketua", 100L)))
        assertFalse(store.setPoll(Poll("g1", 1L, "o", "Ketua", 100L)))
        assertFalse(store.setPoll(Poll("g1", 0L, "o", "Ketua", 50L)))
        assertTrue(store.setPoll(Poll("g1", 2L, "o", "Ketua", 200L)))
        assertEquals(2L, store.poll("g1")!!.pollId)
    }

    @Test
    fun `jawaban absen hanya untuk poll aktif dan yang terbaru menang`() {
        store.setPoll(Poll("g1", 1L, "o", "Ketua", 100L))
        store.addPollReply("g1", 1L, "p1", AbsenReply(AbsenStatus.SAFE, 10L))
        store.addPollReply("g1", 1L, "p1", AbsenReply(AbsenStatus.NEED_HELP, 20L))
        store.addPollReply("g1", 1L, "p1", AbsenReply(AbsenStatus.SAFE, 5L)) // terlambat datang
        store.addPollReply("g1", 99L, "p2", AbsenReply(AbsenStatus.SAFE, 30L)) // poll lain
        val replies = store.poll("g1")!!.replies
        assertEquals(AbsenStatus.NEED_HELP, replies["p1"]!!.status)
        assertFalse("p2" in replies)
    }

    @Test
    fun `jawaban sendiri dan konfirmasinya tercatat`() {
        store.setPoll(Poll("g1", 1L, "o", "Ketua", 100L))
        store.setMyReply("g1", 1L, AbsenStatus.SAFE, delivered = false)
        assertEquals(AbsenStatus.SAFE, store.poll("g1")!!.mine)
        assertFalse(store.poll("g1")!!.mineDelivered)
        store.setMyReply("g1", 1L, AbsenStatus.SAFE, delivered = true)
        assertTrue(store.poll("g1")!!.mineDelivered)
        store.setMyReply("g1", 2L, AbsenStatus.NEED_HELP, delivered = true) // poll lain, diabaikan
        assertEquals(AbsenStatus.SAFE, store.poll("g1")!!.mine)
    }

    @Test
    fun `keluar dari grup menghapus poll grup itu tapi SOS publik tetap`() {
        store.addIncomingSos(SosAlert(1L, "p", "AAAA BBBB", "A", 1L, null))
        store.setOutgoingSos(OutgoingSos(3L, 1L))
        store.setPoll(Poll("g1", 4L, "o", "K", 1L))
        store.clearGroup("g1")
        assertEquals(1, store.incomingSos().size)
        assertNotNull(store.outgoingSos())
        assertNull(store.poll("g1"))
    }
}
