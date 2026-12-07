package dev.kukerjain.siagamesh.mesh.protocol

import dev.kukerjain.siagamesh.crypto.GroupCrypto

/** Mengenkripsi dan membuka body paket dengan channel key grup. Header ikut diautentikasi. */
object PacketSealer {

    /** @throws IllegalArgumentException bila body hasil enkripsi melebihi [Packet.MAX_BODY]. */
    fun seal(packet: Packet, key: ByteArray): Packet {
        require(packet.body.size + GroupCrypto.OVERHEAD <= Packet.MAX_BODY) { "Body terlalu besar" }
        val sealed = GroupCrypto.seal(key, PacketCodec.authenticatedHeader(packet), packet.body)
        return packet.copy(body = sealed)
    }

    /** @return paket dengan body plaintext, atau null bila bukan dari grup pemilik [key] atau sudah diubah. */
    fun open(packet: Packet, key: ByteArray): Packet? {
        val plain = GroupCrypto.open(key, PacketCodec.authenticatedHeader(packet), packet.body) ?: return null
        return packet.copy(body = plain)
    }
}
