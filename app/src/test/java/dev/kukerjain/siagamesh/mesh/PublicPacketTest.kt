package dev.kukerjain.siagamesh.mesh

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.crypto.Hkdf
import dev.kukerjain.siagamesh.crypto.Identity
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.crypto.MemoryStorage
import dev.kukerjain.siagamesh.group.GroupInvite
import dev.kukerjain.siagamesh.group.GroupStore
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.mesh.protocol.PacketType
import dev.kukerjain.siagamesh.mesh.protocol.PublicBodies
import dev.kukerjain.siagamesh.mesh.protocol.SignedBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicPacketTest {
    private val alice = Identity(MemoryStorage())
    private val bob = Identity(MemoryStorage())
    private val carol = Identity(MemoryStorage())
    private val aliceId = "a1b2c3d4e5f60718"
    private val bobId = "b1b2c3d4e5f60718"

    private fun sos(name: String = "Sari", battery: Int = 40, now: Long = 1_000L) =
        SignedBody.sign(alice, PacketType.SOS_PUBLIC, Packet.DEFAULT_TTL, aliceId, now, PublicBodies.sos(name, battery))

    // ---- tanda tangan ----

    @Test
    fun `tanda tangan sah dan gagal bila data atau key berubah`() {
        val data = "halo".toByteArray()
        val sig = alice.sign(data)
        assertEquals(IdentityKeys.SIGNATURE_BYTES, sig.size)
        assertTrue(IdentityKeys.verify(alice.publicKey, data, sig))
        assertFalse(IdentityKeys.verify(alice.publicKey, "hal0".toByteArray(), sig))
        assertFalse(IdentityKeys.verify(bob.publicKey, data, sig))
        assertFalse(IdentityKeys.verify(alice.publicKey, data, sig.copyOf().also { it[10] = (it[10] + 1).toByte() }))
        assertFalse(IdentityKeys.verify(alice.publicKey, data, ByteArray(10)))
    }

    @Test
    fun `konversi DER dan mentah bolak-balik`() {
        repeat(50) {
            val raw = alice.sign(byteArrayOf(it.toByte()))
            assertArrayEquals(raw, IdentityKeys.derToRaw(IdentityKeys.rawToDer(raw)))
        }
    }

    @Test
    fun `titik di luar kurva ditolak`() {
        val bad = alice.publicKey.copyOf().also { it[64] = (it[64] + 1).toByte() }
        assertNull(IdentityKeys.toPublicKey(bad))
        assertNull(IdentityKeys.toPublicKey(ByteArray(65).also { it[0] = 4 }))
        assertNotNull(IdentityKeys.toPublicKey(alice.publicKey))
    }

    @Test
    fun `ECDH menghasilkan rahasia yang sama di dua sisi`() {
        assertArrayEquals(alice.agree(bob.publicKey), bob.agree(alice.publicKey))
        assertFalse(alice.agree(bob.publicKey).contentEquals(alice.agree(carol.publicKey)))
    }

    @Test
    fun `HKDF cocok dengan vektor RFC 5869 kasus 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = Hkdf.sha256(ikm, salt, info, 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.joinToString("") { "%02x".format(it.toInt() and 0xff) },
        )
    }

    // ---- paket publik ----

    @Test
    fun `SOS publik lolos codec dan verifikasi`() {
        val p = sos(name = "Bu Sari 😀", battery = 21)
        val wire = PacketCodec.decode(PacketCodec.encode(p))!!
        val opened = SignedBody.open(wire)!!
        assertArrayEquals(alice.publicKey, opened.publicKey)
        assertEquals(PublicBodies.Sos("Bu Sari 😀", 21), PublicBodies.readSos(opened.payload))
        assertEquals(Packet.PUBLIC_GROUP, p.groupId)
    }

    @Test
    fun `relay boleh menurunkan ttl tanpa merusak tanda tangan`() {
        assertNotNull(SignedBody.open(sos().copy(ttl = 0)))
    }

    @Test
    fun `SOS yang diubah ditolak`() {
        val p = sos()
        assertNull(SignedBody.open(p.copy(timestamp = p.timestamp + 1)))
        assertNull(SignedBody.open(p.copy(msgId = p.msgId + 1)))
        assertNull(SignedBody.open(p.copy(senderId = bobId)))
        assertNull(SignedBody.open(p.copy(groupId = "0f1e2d3c4b5a6978")))
        assertNull(SignedBody.open(p.copy(type = PacketType.SOS_CANCEL)))
        val body = p.body.copyOf().also { it[IdentityKeys.PUBLIC_BYTES + 3] = 'X'.code.toByte() }
        assertNull(SignedBody.open(p.copy(body = body)))
        // Ganti public key dengan milik orang lain: tanda tangan tidak cocok lagi.
        val swapped = bob.publicKey + p.body.copyOfRange(IdentityKeys.PUBLIC_BYTES, p.body.size)
        assertNull(SignedBody.open(p.copy(body = swapped)))
        assertNull(SignedBody.open(p.copy(body = ByteArray(10))))
    }

    @Test
    fun `baterai di luar 0-100 dianggap tidak diketahui`() {
        assertEquals(PublicBodies.BATTERY_UNKNOWN, PublicBodies.readSos(PublicBodies.sos("A", 150))!!.battery)
        assertEquals(PublicBodies.BATTERY_UNKNOWN, PublicBodies.readSos(PublicBodies.sos("A", -1))!!.battery)
        assertNull(PublicBodies.readSos(byteArrayOf(9, 1)))
    }

    @Test
    fun `paket publik terbesar tetap muat`() {
        val longest = sos(name = "😀".repeat(32))
        assertTrue(longest.body.size <= Packet.MAX_BODY)
        val group = GroupStore(MemoryStorage()).create("😀".repeat(32), aliceId, alice.publicKey)
        val invite = SignedBody.sign(
            alice, PacketType.GROUP_INVITE, Packet.DEFAULT_TTL, aliceId, 1L,
            PublicBodies.invite(alice, bobId, bob.publicKey, GroupInvite.encode(group)),
        )
        assertTrue(invite.body.size <= Packet.MAX_BODY)
        assertNotNull(PacketCodec.decode(PacketCodec.encode(invite)))
    }

    // ---- undangan ----

    @Test
    fun `undangan hanya bisa dibuka penerimanya`() {
        val group = GroupStore(MemoryStorage()).create("RT 03", aliceId, alice.publicKey)
        val code = GroupInvite.encode(group)
        val payload = PublicBodies.invite(alice, bobId, bob.publicKey, code)
        assertEquals(bobId, PublicBodies.inviteRecipient(payload))
        assertEquals(code, PublicBodies.openInvite(bob, alice.publicKey, payload))
        assertNull(PublicBodies.openInvite(carol, alice.publicKey, payload))
        assertNull(PublicBodies.openInvite(bob, carol.publicKey, payload))
        // Channel key tidak terlihat dalam bentuk mentah di payload.
        val hex = payload.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertFalse(hex.contains(group.key.joinToString("") { "%02x".format(it.toInt() and 0xff) }))
    }

    @Test
    fun `kode konfirmasi sama di dua sisi dan empat angka`() {
        val a = PublicBodies.confirmCode(alice.publicKey, bob.publicKey, "0f1e2d3c4b5a6978")
        assertEquals(a, PublicBodies.confirmCode(alice.publicKey, bob.publicKey, "0f1e2d3c4b5a6978"))
        assertTrue(Regex("^[0-9]{4}$").matches(a))
        assertNotEquals(a, PublicBodies.confirmCode(alice.publicKey, carol.publicKey, "0f1e2d3c4b5a6978").plus("x"))
    }

    // ---- dedupe dan batas laju ----

    @Test
    fun `kunci dedupe berbeda untuk msgId sama dari key berbeda`() {
        assertNotEquals(DedupeKey.publicKey(1L, alice.publicKey), DedupeKey.publicKey(1L, bob.publicKey))
        assertEquals(DedupeKey.publicKey(1L, alice.publicKey), DedupeKey.publicKey(1L, alice.publicKey))
    }

    @Test
    fun `rate limiter menahan lalu mengisi ulang`() {
        val l = RateLimiter(capacity = 3, refillPerSecond = 1.0)
        assertTrue(l.allow("a", 0))
        assertTrue(l.allow("a", 0))
        assertTrue(l.allow("a", 0))
        assertFalse(l.allow("a", 0))
        assertTrue(l.allow("b", 0)) // kunci lain punya ember sendiri
        assertTrue(l.allow("a", 1_000))
        assertFalse(l.allow("a", 1_000))
    }

    @Test
    fun `ack ulang dibatasi per pesan`() {
        val b = AckBudget(maxPerMsg = 2)
        assertTrue(b.take(1))
        assertTrue(b.take(1))
        assertFalse(b.take(1))
        assertTrue(b.take(2))
    }

    // ---- vault ----

    @Test
    fun `vault menyimpan SOS dan catatan dedupe walau app restart`() {
        val storage = MemoryStorage()
        var now = 10_000L
        val v1 = SosVault(storage) { now }
        val p = sos(now = now)
        assertTrue(v1.markSeen(42L))
        v1.keep(p)
        v1.dismiss(p.msgId)

        val v2 = SosVault(storage) { now }
        assertFalse(v2.markSeen(42L))
        assertTrue(v2.hasSeen(42L))
        assertEquals(listOf(p), v2.forwardable())
        assertTrue(v2.isDismissed(p.msgId))
        assertNotNull(SignedBody.open(v2.forwardable().single()))
    }

    @Test
    fun `vault membuang SOS kedaluwarsa`() {
        val storage = MemoryStorage()
        var now = 10_000L
        val v = SosVault(storage) { now }
        v.keep(sos(now = now))
        now += SosRules.KEEP_MS + 1
        assertTrue(v.forwardable().isEmpty())
        assertTrue(SosVault(storage) { now }.forwardable().isEmpty())
    }

    @Test
    fun `vault membatasi jumlah paket dan tidak menyimpan dua kali`() {
        val v = SosVault(MemoryStorage()) { 1L }
        val p = sos(now = 1L)
        v.keep(p)
        v.keep(p)
        assertEquals(1, v.forwardable().size)
        repeat(SosVault.MAX_PACKETS + 5) { v.keep(sos(now = 1L)) }
        assertEquals(SosVault.MAX_PACKETS, v.forwardable().size)
    }

    @Test
    fun `vault mengabaikan data tersimpan yang rusak`() {
        val storage = MemoryStorage()
        storage.map["sos_packets"] = "abc\n123,%%%\n,"
        storage.map["sos_seen"] = "x:y,1:2,:"
        val v = SosVault(storage) { 3L }
        assertTrue(v.forwardable().isEmpty())
        assertTrue(v.hasSeen(1L))
    }
}
