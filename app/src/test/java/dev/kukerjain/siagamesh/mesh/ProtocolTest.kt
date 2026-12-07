package dev.kukerjain.siagamesh.mesh

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.mesh.protocol.Bodies
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.mesh.protocol.PacketSealer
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
    private val group = "0f1e2d3c4b5a6978"
    private val pub = IdentityKeys.generate().publicKey

    @Test
    fun `paket bisa di-encode lalu di-decode kembali`() {
        val p = Packet(PacketType.CHAT, 1, 42L, sender, group, 1_700_000_000_000L, "halo".toByteArray())
        val bytes = PacketCodec.encode(p)
        assertEquals(Packet.HEADER_SIZE + 4, bytes.size)
        assertEquals(p, PacketCodec.decode(bytes))
    }

    @Test
    fun `decode menolak bytes rusak`() {
        val bytes = PacketCodec.encode(Bodies.hello(sender, group, pub, "Sari", 1L))
        assertNull(PacketCodec.decode(bytes.copyOf(bytes.size - 1)))
        assertNull(PacketCodec.decode(bytes.copyOf(10)))
        assertNull(PacketCodec.decode(bytes.copyOf().also { it[0] = 9 }))
        assertNull(PacketCodec.decode(bytes.copyOf().also { it[1] = 99 }))
    }

    @Test
    fun `body terlalu besar ditolak saat encode`() {
        val p = Packet(PacketType.CHAT, 1, 1L, sender, group, 0L, ByteArray(Packet.MAX_BODY + 1))
        assertTrue(runCatching { PacketCodec.encode(p) }.isFailure)
    }

    @Test
    fun `reassembler menyusun paket dari potongan kecil`() {
        val p = Bodies.chat(sender, group, "Bu Sari", "Ada yang butuh air? ".repeat(10), 5L)
        val chunks = fragment(PacketCodec.encode(p), 20)
        assertTrue(chunks.size > 1)
        val r = Reassembler()
        assertEquals(listOf(p), chunks.flatMap { r.feed(it) })
    }

    @Test
    fun `reassembler memisahkan dua paket yang menempel`() {
        val a = Bodies.hello(sender, group, pub, "A", 1L)
        val b = Bodies.chat(sender, group, "A", "hai", 2L)
        assertEquals(listOf(a, b), Reassembler().feed(PacketCodec.encode(a) + PacketCodec.encode(b)))
    }

    @Test
    fun `reassembler pulih setelah byte sampah`() {
        val r = Reassembler()
        assertTrue(r.feed(ByteArray(40) { 0x7f }).isEmpty())
        val p = Bodies.hello(sender, group, pub, "A", 1L)
        assertEquals(listOf(p), r.feed(PacketCodec.encode(p)))
    }

    @Test
    fun `fragment membagi sesuai ukuran`() {
        assertEquals(listOf(20, 20, 10), fragment(ByteArray(50), 20).map { it.size })
        assertEquals(1, fragment(ByteArray(5), 20).size)
    }

    @Test
    fun `body hello chat dan ack terbaca kembali`() {
        val hello = Bodies.readHello(Bodies.hello(sender, group, pub, "Bu Sari", 1L))!!
        assertTrue(pub.contentEquals(hello.publicKey))
        assertEquals("Bu Sari", hello.name)
        assertEquals(
            Bodies.ChatBody("Pak RT", "Kumpul jam 7 😀"),
            Bodies.readChat(Bodies.chat(sender, group, "Pak RT", "Kumpul jam 7 😀", 1L)),
        )
        assertEquals(77L, Bodies.readAck(Bodies.ack(sender, group, 77L, 1L)))
        assertNull(Bodies.readChat(Packet(PacketType.CHAT, 1, 1L, sender, group, 0L, byteArrayOf(5, 1))))
        assertNull(Bodies.readHello(Packet(PacketType.HELLO, 0, 1L, sender, group, 0L, ByteArray(10))))
    }

    @Test
    fun `chat terpanjang yang diizinkan UI tetap muat setelah dienkripsi`() {
        val key = GroupCrypto.newKey()
        val name = "😀".repeat(32)
        val text = "😀".repeat(Bodies.MAX_TEXT_CHARS)
        val sealed = PacketSealer.seal(Bodies.chat(sender, group, name, text, 1L), key)
        val decoded = PacketCodec.decode(PacketCodec.encode(sealed))
        assertNotNull(decoded)
        assertEquals(Bodies.ChatBody(name, text), Bodies.readChat(PacketSealer.open(decoded!!, key)!!))
    }

    @Test
    fun `sealer hanya bisa dibuka dengan kunci yang sama`() {
        val key = GroupCrypto.newKey()
        val plain = Bodies.chat(sender, group, "A", "rahasia", 1L)
        val sealed = PacketSealer.seal(plain, key)
        assertFalse(sealed.body.contentEquals(plain.body))
        assertEquals(plain, PacketSealer.open(sealed, key))
        assertNull(PacketSealer.open(sealed, GroupCrypto.newKey()))
    }

    @Test
    fun `header yang diubah membuat paket ditolak tapi ttl boleh berubah`() {
        val key = GroupCrypto.newKey()
        val sealed = PacketSealer.seal(Bodies.chat(sender, group, "A", "hai", 1L), key)
        assertNull(PacketSealer.open(sealed.copy(senderId = "ffffffffffffffff"), key))
        assertNull(PacketSealer.open(sealed.copy(groupId = "ffffffffffffffff"), key))
        assertNull(PacketSealer.open(sealed.copy(msgId = sealed.msgId + 1), key))
        assertNull(PacketSealer.open(sealed.copy(timestamp = sealed.timestamp + 1), key))
        assertNull(PacketSealer.open(sealed.copy(type = PacketType.ACK), key))
        assertNotNull(PacketSealer.open(sealed.copy(ttl = 0), key)) // relay menurunkan ttl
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
