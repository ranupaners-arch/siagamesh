package dev.kukerjain.siagamesh.mesh

import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.mesh.protocol.PacketType
import dev.kukerjain.siagamesh.mesh.protocol.Reassembler
import dev.kukerjain.siagamesh.mesh.protocol.SeenCache
import dev.kukerjain.siagamesh.mesh.protocol.fragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private val sender = "a1b2c3d4e5f60718"

    @Test
    fun `paket bisa di-encode lalu di-decode kembali`() {
        val p = Packet(PacketType.CHAT, 1, 42L, sender, 1_700_000_000_000L, "halo".toByteArray())
        val bytes = PacketCodec.encode(p)
        assertEquals(Packet.HEADER_SIZE + 4, bytes.size)
        assertEquals(p, PacketCodec.decode(bytes))
    }

    @Test
    fun `decode menolak bytes rusak`() {
        val bytes = PacketCodec.encode(Bodies.hello(sender, "Sari", 1L))
        assertNull(PacketCodec.decode(bytes.copyOf(bytes.size - 1)))
        assertNull(PacketCodec.decode(bytes.copyOf(10)))
        val badVersion = bytes.copyOf().also { it[0] = 9 }
        assertNull(PacketCodec.decode(badVersion))
        val badType = bytes.copyOf().also { it[1] = 99 }
        assertNull(PacketCodec.decode(badType))
    }

    @Test
    fun `body terlalu besar ditolak saat encode`() {
        val p = Packet(PacketType.CHAT, 1, 1L, sender, 0L, ByteArray(Packet.MAX_BODY + 1))
        assertTrue(runCatching { PacketCodec.encode(p) }.isFailure)
    }

    @Test
    fun `reassembler menyusun paket dari potongan kecil`() {
        val p = Bodies.chat(sender, "Bu Sari", "Ada yang butuh air? ".repeat(10), 5L)
        val chunks = fragment(PacketCodec.encode(p), 20)
        assertTrue(chunks.size > 1)
        val r = Reassembler()
        val out = chunks.flatMap { r.feed(it) }
        assertEquals(listOf(p), out)
    }

    @Test
    fun `reassembler memisahkan dua paket yang menempel`() {
        val a = Bodies.hello(sender, "A", 1L)
        val b = Bodies.chat(sender, "A", "hai", 2L)
        val joined = PacketCodec.encode(a) + PacketCodec.encode(b)
        assertEquals(listOf(a, b), Reassembler().feed(joined))
    }

    @Test
    fun `reassembler pulih setelah byte sampah`() {
        val r = Reassembler()
        assertTrue(r.feed(ByteArray(40) { 0x7f }).isEmpty())
        val p = Bodies.hello(sender, "A", 1L)
        assertEquals(listOf(p), r.feed(PacketCodec.encode(p)))
    }

    @Test
    fun `fragment membagi sesuai ukuran`() {
        val chunks = fragment(ByteArray(50), 20)
        assertEquals(listOf(20, 20, 10), chunks.map { it.size })
        assertEquals(1, fragment(ByteArray(5), 20).size)
    }

    @Test
    fun `body chat dan ack terbaca kembali`() {
        val chat = Bodies.readChat(Bodies.chat(sender, "Pak RT", "Kumpul jam 7 😀", 1L))
        assertEquals(Bodies.ChatBody("Pak RT", "Kumpul jam 7 😀"), chat)
        assertEquals(77L, Bodies.readAck(Bodies.ack(sender, 77L, 1L)))
        assertNull(Bodies.readChat(Packet(PacketType.CHAT, 1, 1L, sender, 0L, byteArrayOf(5, 1))))
    }

    @Test
    fun `chat terpanjang yang diizinkan UI tetap muat`() {
        val name = "😀".repeat(32)
        val text = "😀".repeat(Bodies.MAX_TEXT_CHARS)
        assertNotNull(PacketCodec.decode(PacketCodec.encode(Bodies.chat(sender, name, text, 1L))))
    }

    @Test
    fun `seen cache mendeteksi duplikat dan membuang yang tertua`() {
        val c = SeenCache(capacity = 2)
        assertTrue(c.markNew(1))
        assertFalse(c.markNew(1))
        assertTrue(c.markNew(2))
        assertTrue(c.markNew(3)) // 1 terbuang
        assertTrue(c.markNew(1))
    }
}
