package dev.kukerjain.siagamesh.group

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.profile.DeviceId
import dev.kukerjain.siagamesh.storage.KeyValueStorage

/**
 * Daftar grup yang diikuti perangkat ini, disimpan lokal. Tiap grup disimpan sebagai
 * kode undangannya sendiri, jadi format simpan dan format QR selalu sama.
 *
 * Channel key tersimpan apa adanya di penyimpanan privat app (backup dimatikan).
 */
class GroupStore(private val storage: KeyValueStorage) {

    sealed interface JoinResult {
        data class Joined(val group: Group) : JoinResult
        /** Sudah jadi anggota; data lama dipertahankan. */
        data class AlreadyMember(val group: Group) : JoinResult
    }

    private val groups = LinkedHashMap<String, Group>()
    private var loaded = false

    @Synchronized
    fun list(): List<Group> {
        load()
        return groups.values.toList()
    }

    @Synchronized
    fun get(id: String): Group? {
        load()
        return groups[id]
    }

    /** Buat grup baru dengan channel key acak. [name] harus sudah divalidasi. */
    @Synchronized
    fun create(name: String, ownerId: String, ownerPublicKey: ByteArray): Group {
        load()
        val group = Group(newId(), name, GroupCrypto.newKey(), ownerId, ownerPublicKey)
        persist(group)
        return group
    }

    @Synchronized
    fun join(group: Group): JoinResult {
        load()
        groups[group.id]?.let { return JoinResult.AlreadyMember(it) }
        persist(group)
        return JoinResult.Joined(group)
    }

    @Synchronized
    fun remove(id: String) {
        load()
        if (groups.remove(id) == null) return
        storage.remove(KEY_PREFIX + id)
        saveIds()
    }

    private fun persist(group: Group) {
        groups[group.id] = group
        storage.putString(KEY_PREFIX + group.id, GroupInvite.encode(group))
        saveIds()
    }

    private fun saveIds() {
        storage.putString(KEY_IDS, groups.keys.joinToString(","))
    }

    private fun load() {
        if (loaded) return
        loaded = true
        storage.getString(KEY_IDS)?.split(',')?.filter { it.isNotEmpty() }?.forEach { id ->
            val code = storage.getString(KEY_PREFIX + id) ?: return@forEach
            val decoded = GroupInvite.decode(code)
            // Entri rusak dilewati, bukan membuat app crash.
            if (decoded is GroupInvite.Result.Valid && decoded.group.id == id) groups[id] = decoded.group
        }
    }

    private fun newId(): String {
        while (true) {
            val id = DeviceId.generate()
            if (id !in groups) return id
        }
    }

    private companion object {
        const val KEY_IDS = "group_ids"
        const val KEY_PREFIX = "group."
    }
}
