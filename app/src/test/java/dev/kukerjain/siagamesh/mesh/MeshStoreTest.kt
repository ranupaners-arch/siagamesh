package dev.kukerjain.siagamesh.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshStoreTest {
    private var now = 1_000L
    private val store = MeshStore(clock = { now }, dispatch = { it.run() })

    @Test
    fun `peer dicatat dan nama lama dipertahankan`() {
        store.peerSeen("aa", "Sari", connected = true)
        now = 2_000L
        store.peerSeen("aa")
        val p = store.peers().single()
        assertEquals("Sari", p.name)
        assertTrue(p.connected)
        assertEquals(2_000L, p.lastSeen)
        assertEquals(1, store.connectedCount())
    }

    @Test
    fun `status selain RUNNING memutus semua peer`() {
        store.setStatus(MeshStatus.RUNNING)
        store.peerSeen("aa", connected = true)
        store.setStatus(MeshStatus.BLUETOOTH_OFF)
        assertFalse(store.peers().single().connected)
    }

    @Test
    fun `pesan duplikat diabaikan dan status pesan bisa berubah`() {
        val m = ChatMessage("g1", 1L, "me", "Aku", "hai", 1L, true, MessageState.SENDING)
        store.addMessage(m)
        store.addMessage(m)
        assertEquals(1, store.messages("g1").size)
        store.setMessageState("g1", 1L, MessageState.DELIVERED)
        assertEquals(MessageState.DELIVERED, store.messages("g1").single().state)
    }

    @Test
    fun `riwayat dibatasi per grup`() {
        store.addMessage(ChatMessage("sepi", 999L, "x", "X", "t", 0L, false, MessageState.RECEIVED))
        repeat(MeshStore.MAX_MESSAGES + 5) {
            store.addMessage(ChatMessage("ramai", it.toLong(), "x", "X", "t", 0L, false, MessageState.RECEIVED))
        }
        assertEquals(MeshStore.MAX_MESSAGES, store.messages("ramai").size)
        assertEquals(5L, store.messages("ramai").first().msgId)
        assertEquals(1, store.messages("sepi").size)
    }

    @Test
    fun `pesan dan anggota dipisah per grup`() {
        store.addMessage(ChatMessage("g1", 1L, "x", "X", "satu", 0L, false, MessageState.RECEIVED))
        store.addMessage(ChatMessage("g2", 1L, "x", "X", "dua", 0L, false, MessageState.RECEIVED))
        assertEquals("satu", store.messages("g1").single().text)
        assertEquals("dua", store.messages("g2").single().text)
        store.peerSeen("aa", "Sari", connected = true, groupId = "g1")
        store.peerSeen("bb", "Budi", connected = true, groupId = "g2")
        store.peerSeen("aa", groupId = "g2")
        assertEquals(listOf("aa"), store.members("g1").map { it.id })
        assertEquals(setOf("aa", "bb"), store.members("g2").map { it.id }.toSet())
    }

    @Test
    fun `keluar dari grup menghapus riwayat dan keanggotaan`() {
        store.addMessage(ChatMessage("g1", 1L, "x", "X", "satu", 0L, false, MessageState.RECEIVED))
        store.peerSeen("aa", "Sari", groupId = "g1")
        store.clearGroup("g1")
        assertTrue(store.messages("g1").isEmpty())
        assertTrue(store.members("g1").isEmpty())
        assertEquals("Sari", store.nameOf("aa"))
    }

    @Test
    fun `listener diberi tahu saat berubah`() {
        var count = 0
        store.addListener { count++ }
        store.peerSeen("aa")
        store.setStatus(MeshStatus.RUNNING)
        assertEquals(2, count)
    }
}
