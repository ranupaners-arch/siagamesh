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
        val m = ChatMessage(1L, "me", "Aku", "hai", 1L, true, MessageState.SENDING)
        store.addMessage(m)
        store.addMessage(m)
        assertEquals(1, store.messages().size)
        store.setMessageState(1L, MessageState.DELIVERED)
        assertEquals(MessageState.DELIVERED, store.messages().single().state)
    }

    @Test
    fun `riwayat dibatasi`() {
        repeat(MeshStore.MAX_MESSAGES + 5) {
            store.addMessage(ChatMessage(it.toLong(), "x", "X", "t", 0L, false, MessageState.RECEIVED))
        }
        assertEquals(MeshStore.MAX_MESSAGES, store.messages().size)
        assertEquals(5L, store.messages().first().msgId)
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
