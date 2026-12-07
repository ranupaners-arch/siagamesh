package dev.kukerjain.siagamesh.crypto

import dev.kukerjain.siagamesh.storage.KeyValueStorage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class MemoryStorage : KeyValueStorage {
    val map = HashMap<String, String>()
    override fun getString(key: String) = map[key]
    override fun putString(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}

class CryptoTest {
    private val key = GroupCrypto.newKey()
    private val aad = byteArrayOf(1, 2, 3)

    @Test
    fun `enkripsi lalu dekripsi mengembalikan data asli`() {
        val sealed = GroupCrypto.seal(key, aad, "halo warga".toByteArray())
        assertEquals("halo warga".length + GroupCrypto.OVERHEAD, sealed.size)
        assertArrayEquals("halo warga".toByteArray(), GroupCrypto.open(key, aad, sealed))
    }

    @Test
    fun `nonce berbeda tiap pesan`() {
        val a = GroupCrypto.seal(key, aad, "sama".toByteArray())
        val b = GroupCrypto.seal(key, aad, "sama".toByteArray())
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `kunci salah aad salah atau data diubah ditolak`() {
        val sealed = GroupCrypto.seal(key, aad, "halo".toByteArray())
        assertNull(GroupCrypto.open(GroupCrypto.newKey(), aad, sealed))
        assertNull(GroupCrypto.open(key, byteArrayOf(9), sealed))
        assertNull(GroupCrypto.open(key, aad, sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }))
        assertNull(GroupCrypto.open(key, aad, sealed.copyOf(GroupCrypto.OVERHEAD - 1)))
        assertNull(GroupCrypto.open(ByteArray(5), aad, sealed))
    }

    @Test
    fun `body kosong tetap bisa dienkripsi`() {
        val sealed = GroupCrypto.seal(key, aad, ByteArray(0))
        assertArrayEquals(ByteArray(0), GroupCrypto.open(key, aad, sealed))
    }

    @Test
    fun `base64url bolak-balik untuk semua panjang`() {
        val r = Random(1)
        for (n in 0..40) {
            val data = ByteArray(n).also(r::nextBytes)
            val text = Base64Url.encode(data)
            assertTrue(text.all { it.isLetterOrDigit() || it == '-' || it == '_' })
            assertArrayEquals(data, Base64Url.decode(text))
        }
    }

    @Test
    fun `base64url cocok dengan vektor RFC 4648`() {
        assertEquals("Zm9vYmFy", Base64Url.encode("foobar".toByteArray()))
        assertEquals("Zm9vYg", Base64Url.encode("foob".toByteArray()))
        assertEquals("-___", Base64Url.encode(byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0xff.toByte())))
        assertNull(Base64Url.decode("abc$"))
        assertNull(Base64Url.decode("abcde")) // panjang mod 4 == 1 mustahil
    }

    @Test
    fun `public key identitas 65 byte dan stabil antar pemanggilan`() {
        val storage = MemoryStorage()
        val first = Identity(storage).publicKey
        assertEquals(IdentityKeys.PUBLIC_BYTES, first.size)
        assertTrue(IdentityKeys.isValidPublicKey(first))
        assertArrayEquals(first, Identity(storage).publicKey) // instance baru, penyimpanan sama
    }

    @Test
    fun `identitas dibuat ulang bila data rusak`() {
        val storage = MemoryStorage()
        val first = Identity(storage).publicKey
        storage.map["identity_public"] = "bukan-key"
        val second = Identity(storage).publicKey
        assertTrue(IdentityKeys.isValidPublicKey(second))
        assertNotEquals(first.toList(), second.toList())
    }

    @Test
    fun `key pair berbeda tiap perangkat`() {
        assertNotEquals(IdentityKeys.generate().publicKey.toList(), IdentityKeys.generate().publicKey.toList())
    }
}
