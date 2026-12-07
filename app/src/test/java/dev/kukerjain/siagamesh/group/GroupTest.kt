package dev.kukerjain.siagamesh.group

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.crypto.MemoryStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupTest {
    private val owner = "a1b2c3d4e5f60718"
    private val pub = IdentityKeys.generate().publicKey

    private fun newGroup(name: String = "RT 03 😀") = GroupStore(MemoryStorage()).create(name, owner, pub)

    @Test
    fun `invite bolak-balik tanpa kehilangan data`() {
        val g = newGroup()
        val code = GroupInvite.encode(g)
        assertTrue(code.startsWith(GroupInvite.PREFIX))
        assertEquals(GroupInvite.Result.Valid(g), GroupInvite.decode(code))
    }

    @Test
    fun `invite muat di QR dengan nama terpanjang`() {
        val g = newGroup("😀".repeat(32))
        // Batas praktis QR ECC L mode byte versi 40 ≈ 2953 byte; target kita jauh di bawahnya.
        assertTrue(GroupInvite.encode(g).length < 400)
    }

    @Test
    fun `invite toleran spasi dan baris baru hasil tempel`() {
        val g = newGroup()
        val code = GroupInvite.encode(g)
        val messy = "  " + code.chunked(40).joinToString("\n") + " \n"
        assertEquals(GroupInvite.Result.Valid(g), GroupInvite.decode(messy))
    }

    @Test
    fun `invite rusak atau salah ketik ditolak`() {
        val code = GroupInvite.encode(newGroup())
        assertEquals(GroupInvite.Result.Invalid, GroupInvite.decode(""))
        assertEquals(GroupInvite.Result.Invalid, GroupInvite.decode("halo"))
        assertEquals(GroupInvite.Result.Invalid, GroupInvite.decode(code.removePrefix(GroupInvite.PREFIX)))
        assertEquals(GroupInvite.Result.Invalid, GroupInvite.decode(code.dropLast(1)))
        val i = code.length / 2
        val flipped = code.substring(0, i) + (if (code[i] == 'A') 'B' else 'A') + code.substring(i + 1)
        assertEquals(GroupInvite.Result.Invalid, GroupInvite.decode(flipped))
    }

    @Test
    fun `grup menolak id dan key yang tidak valid`() {
        assertTrue(runCatching { Group("xyz", "A", GroupCrypto.newKey(), owner, pub) }.isFailure)
        assertTrue(runCatching { Group("0f1e2d3c4b5a6978", "A", ByteArray(5), owner, pub) }.isFailure)
        assertTrue(runCatching { Group("0f1e2d3c4b5a6978", "A", GroupCrypto.newKey(), owner, ByteArray(65)) }.isFailure)
    }

    @Test
    fun `toString tidak membocorkan key`() {
        val g = newGroup()
        assertTrue(!g.toString().contains(g.key.joinToString("")))
    }

    @Test
    fun `store menyimpan grup dan memuatnya kembali`() {
        val storage = MemoryStorage()
        val a = GroupStore(storage).create("RT 03", owner, pub)
        val b = GroupStore(storage).create("Keluarga", owner, pub)
        val reloaded = GroupStore(storage)
        assertEquals(listOf(a, b), reloaded.list())
        assertEquals(a, reloaded.get(a.id))
    }

    @Test
    fun `join grup baru dan grup yang sudah diikuti`() {
        val g = newGroup()
        val store = GroupStore(MemoryStorage())
        assertEquals(GroupStore.JoinResult.Joined(g), store.join(g))
        assertEquals(GroupStore.JoinResult.AlreadyMember(g), store.join(g))
        assertEquals(1, store.list().size)
    }

    @Test
    fun `join dengan id sama tapi key beda tidak menimpa grup lama`() {
        val store = GroupStore(MemoryStorage())
        val original = store.create("Asli", owner, pub)
        val impostor = Group(original.id, "Palsu", GroupCrypto.newKey(), owner, pub)
        assertEquals(GroupStore.JoinResult.AlreadyMember(original), store.join(impostor))
        assertEquals("Asli", store.get(original.id)!!.name)
    }

    @Test
    fun `keluar dari grup menghapusnya permanen`() {
        val storage = MemoryStorage()
        val store = GroupStore(storage)
        val g = store.create("RT", owner, pub)
        store.remove(g.id)
        assertTrue(store.list().isEmpty())
        assertTrue(GroupStore(storage).list().isEmpty())
        assertTrue(storage.map.keys.none { it.startsWith("group.") })
    }

    @Test
    fun `entri rusak dilewati saat memuat`() {
        val storage = MemoryStorage()
        val good = GroupStore(storage).create("RT", owner, pub)
        storage.map["group_ids"] = "deadbeefdeadbeef," + good.id
        storage.map["group.deadbeefdeadbeef"] = "sampah"
        assertEquals(listOf(good), GroupStore(storage).list())
    }

    @Test
    fun `id dan key grup unik`() {
        val store = GroupStore(MemoryStorage())
        val a = store.create("A", owner, pub)
        val b = store.create("B", owner, pub)
        assertNotEquals(a.id, b.id)
        assertNotEquals(a.key.toList(), b.key.toList())
        assertTrue(a.isOwner(owner))
    }
}
