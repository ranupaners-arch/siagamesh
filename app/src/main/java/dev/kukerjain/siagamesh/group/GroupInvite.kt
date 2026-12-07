package dev.kukerjain.siagamesh.group

import dev.kukerjain.siagamesh.crypto.Base64Url
import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.profile.DisplayName
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32

/**
 * Undangan grup: isi QR atau teks yang ditempel.
 *
 * Format: `siagamesh:1:` + base64url( versi(1) | groupId(8) | channelKey(32) | ownerId(8) |
 * ownerPublicKey(65) | nama UTF-8 | crc32(4) ). CRC hanya menangkap salah ketik/salin,
 * bukan pengaman: siapa pun yang memegang undangan ini bisa masuk grup.
 */
object GroupInvite {
    const val PREFIX = "siagamesh:1:"
    private const val VERSION = 1
    private const val FIXED = 1 + Packet.ID_BYTES + GroupCrypto.KEY_BYTES + Packet.ID_BYTES + IdentityKeys.PUBLIC_BYTES
    private const val CRC_BYTES = 4

    sealed interface Result {
        data class Valid(val group: Group) : Result
        data object Invalid : Result
    }

    fun encode(group: Group): String {
        val name = group.name.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(FIXED + name.size + CRC_BYTES)
        buf.put(VERSION.toByte())
        buf.put(PacketCodec.hexToBytes(group.id))
        buf.put(group.key)
        buf.put(PacketCodec.hexToBytes(group.ownerId))
        buf.put(group.ownerPublicKey)
        buf.put(name)
        buf.putInt(crc(buf.array(), FIXED + name.size))
        return PREFIX + Base64Url.encode(buf.array())
    }

    fun decode(text: String): Result {
        val cleaned = text.filterNot { it.isWhitespace() }
        if (!cleaned.startsWith(PREFIX)) return Result.Invalid
        val bytes = Base64Url.decode(cleaned.removePrefix(PREFIX)) ?: return Result.Invalid
        if (bytes.size < FIXED + 1 + CRC_BYTES) return Result.Invalid
        val body = bytes.size - CRC_BYTES
        if (ByteBuffer.wrap(bytes, body, CRC_BYTES).int != crc(bytes, body)) return Result.Invalid
        if (bytes[0].toInt() != VERSION) return Result.Invalid

        val buf = ByteBuffer.wrap(bytes, 1, body - 1)
        val id = ByteArray(Packet.ID_BYTES).also(buf::get)
        val key = ByteArray(GroupCrypto.KEY_BYTES).also(buf::get)
        val owner = ByteArray(Packet.ID_BYTES).also(buf::get)
        val ownerKey = ByteArray(IdentityKeys.PUBLIC_BYTES).also(buf::get)
        val nameBytes = ByteArray(buf.remaining()).also(buf::get)
        if (!IdentityKeys.isValidPublicKey(ownerKey)) return Result.Invalid

        val rawName = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(nameBytes)).toString()
        } catch (e: CharacterCodingException) {
            return Result.Invalid
        }
        val name = (DisplayName.validate(rawName) as? DisplayName.Result.Valid)?.name ?: return Result.Invalid
        return Result.Valid(
            Group(PacketCodec.bytesToHex(id), name, key, PacketCodec.bytesToHex(owner), ownerKey),
        )
    }

    private fun crc(data: ByteArray, length: Int): Int = CRC32().also { it.update(data, 0, length) }.value.toInt()
}
