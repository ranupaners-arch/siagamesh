package dev.kukerjain.siagamesh.group

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.mesh.protocol.Packet

/**
 * Grup tertutup: siapa pun yang memegang [key] bisa membaca dan menulis di grup ini.
 * [ownerId] dan [ownerPublicKey] adalah ketua yang membuat grup.
 */
class Group(
    /** 8 byte acak, hex 16 karakter. Ikut di header paket. */
    val id: String,
    val name: String,
    val key: ByteArray,
    val ownerId: String,
    val ownerPublicKey: ByteArray,
) {
    init {
        require(isValidId(id)) { "groupId tidak valid" }
        require(key.size == GroupCrypto.KEY_BYTES) { "Channel key harus ${GroupCrypto.KEY_BYTES} byte" }
        require(IdentityKeys.isValidPublicKey(ownerPublicKey)) { "Public key ketua tidak valid" }
    }

    fun isOwner(deviceId: String): Boolean = ownerId == deviceId

    override fun equals(other: Any?): Boolean =
        other is Group && id == other.id && name == other.name && key.contentEquals(other.key) &&
            ownerId == other.ownerId && ownerPublicKey.contentEquals(other.ownerPublicKey)

    override fun hashCode(): Int = id.hashCode()

    // Sengaja tanpa key: jangan sampai bocor ke log.
    override fun toString(): String = "Group(id=$id, name=$name)"

    companion object {
        private val idPattern = Regex("^[0-9a-f]{${Packet.ID_BYTES * 2}}$")
        fun isValidId(id: String): Boolean = idPattern.matches(id)
    }
}
