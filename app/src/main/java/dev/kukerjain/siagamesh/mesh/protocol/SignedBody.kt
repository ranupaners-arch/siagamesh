package dev.kukerjain.siagamesh.mesh.protocol

import dev.kukerjain.siagamesh.crypto.GroupCrypto
import dev.kukerjain.siagamesh.crypto.Hkdf
import dev.kukerjain.siagamesh.crypto.Identity
import dev.kukerjain.siagamesh.crypto.IdentityKeys
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest

/**
 * Body paket publik: `public key (65) | payload | tanda tangan (64)`.
 *
 * Tanda tangan ECDSA menutup header terautentikasi (tipe, msgId, pengirim, grup, timestamp),
 * public key, dan payload. ttl tidak ikut supaya relay bisa menurunkannya.
 * Akibatnya paket tidak bisa diubah atau diaku orang lain, tapi siapa pun tetap bisa membuat
 * key baru dan mengirim paket atas nama apa pun. Nama di paket publik selalu klaim sendiri.
 */
object SignedBody {
    private const val PUB = IdentityKeys.PUBLIC_BYTES
    private const val SIG = IdentityKeys.SIGNATURE_BYTES
    const val OVERHEAD = PUB + SIG

    class Opened(val publicKey: ByteArray, val payload: ByteArray)

    /** Buat paket publik bertanda tangan dari [identity]. */
    fun sign(
        identity: Identity,
        type: PacketType,
        ttl: Int,
        senderId: String,
        now: Long,
        payload: ByteArray,
        msgId: Long = Bodies.newMsgId(),
    ): Packet {
        require(type.isPublic) { "Bukan tipe publik" }
        require(OVERHEAD + payload.size <= Packet.MAX_BODY) { "Payload terlalu besar" }
        val pub = identity.publicKey
        val unsigned = Packet(type, ttl, msgId, senderId, Packet.PUBLIC_GROUP, now, pub + payload)
        val sig = identity.sign(signedData(unsigned))
        return unsigned.copy(body = pub + payload + sig)
    }

    /** @return isi paket bila tanda tangan sah, atau null. */
    fun open(packet: Packet): Opened? {
        if (!packet.type.isPublic || packet.groupId != Packet.PUBLIC_GROUP) return null
        if (packet.body.size < OVERHEAD) return null
        val pub = packet.body.copyOfRange(0, PUB)
        val sig = packet.body.copyOfRange(packet.body.size - SIG, packet.body.size)
        val unsigned = packet.copy(body = packet.body.copyOfRange(0, packet.body.size - SIG))
        if (!IdentityKeys.verify(pub, signedData(unsigned), sig)) return null
        return Opened(pub, packet.body.copyOfRange(PUB, packet.body.size - SIG))
    }

    private fun signedData(unsigned: Packet): ByteArray =
        PacketCodec.authenticatedHeader(unsigned) + unsigned.body
}

/** Payload untuk tiap tipe paket publik (isi di antara public key dan tanda tangan). */
object PublicBodies {
    const val BATTERY_UNKNOWN = 0xff
    private const val SOS_VERSION = 1

    // ---- hello publik ----

    fun hello(name: String): ByteArray = name.toByteArray(Charsets.UTF_8)

    fun readHello(payload: ByteArray): String = String(payload, Charsets.UTF_8)

    // ---- SOS ----

    data class Sos(val name: String, val battery: Int)

    /** `versi(1) | baterai % (1, 0xff = tidak diketahui) | nama UTF-8`. */
    fun sos(name: String, battery: Int): ByteArray {
        val n = name.toByteArray(Charsets.UTF_8)
        val b = if (battery in 0..100) battery else BATTERY_UNKNOWN
        return byteArrayOf(SOS_VERSION.toByte(), b.toByte()) + n
    }

    fun readSos(payload: ByteArray): Sos? {
        if (payload.size < 2 || payload[0].toInt() != SOS_VERSION) return null
        val battery = payload[1].toInt() and 0xff
        return Sos(String(payload, 2, payload.size - 2, Charsets.UTF_8), if (battery <= 100) battery else BATTERY_UNKNOWN)
    }

    // ---- ack dan pembatalan SOS: msgId SOS yang dimaksud ----

    fun msgRef(msgId: Long): ByteArray = ByteBuffer.allocate(8).putLong(msgId).array()

    fun readMsgRef(payload: ByteArray): Long? = if (payload.size == 8) ByteBuffer.wrap(payload).getLong() else null

    // ---- undangan grup ----

    /**
     * `penerima (8) | nonce+ciphertext AES-GCM`. Kunci = HKDF(ECDH(pengundang, penerima)).
     * Isi terenkripsi adalah kode undangan grup ([dev.kukerjain.siagamesh.group.GroupInvite]).
     */
    fun invite(identity: Identity, recipientId: String, recipientPublicKey: ByteArray, inviteCode: String): ByteArray {
        val key = inviteKey(identity.agree(recipientPublicKey), identity.publicKey, recipientPublicKey)
        val rid = PacketCodec.hexToBytes(recipientId)
        val sealed = GroupCrypto.seal(key, INVITE_AAD + rid, inviteCode.toByteArray(Charsets.UTF_8))
        return rid + sealed
    }

    fun inviteRecipient(payload: ByteArray): String? =
        if (payload.size > Packet.ID_BYTES) PacketCodec.bytesToHex(payload.copyOfRange(0, Packet.ID_BYTES)) else null

    /** @return kode undangan, atau null bila bukan untuk [identity] atau rusak. */
    fun openInvite(identity: Identity, senderPublicKey: ByteArray, payload: ByteArray): String? {
        if (payload.size <= Packet.ID_BYTES + GroupCrypto.OVERHEAD) return null
        val rid = payload.copyOfRange(0, Packet.ID_BYTES)
        val shared = try { identity.agree(senderPublicKey) } catch (e: GeneralSecurityException) { return null }
        val key = inviteKey(shared, senderPublicKey, identity.publicKey)
        val plain = GroupCrypto.open(key, INVITE_AAD + rid, payload.copyOfRange(Packet.ID_BYTES, payload.size)) ?: return null
        return String(plain, Charsets.UTF_8)
    }

    /**
     * Kode 4 angka yang sama di HP pengundang dan yang diundang. Kalau berbeda, undangan tidak
     * sampai ke HP yang dimaksud (mis. ada yang memakai nama orang lain).
     */
    fun confirmCode(inviterPublicKey: ByteArray, inviteePublicKey: ByteArray, groupId: String): String {
        val d = MessageDigest.getInstance("SHA-256")
            .digest("siagamesh-kode".toByteArray() + inviterPublicKey + inviteePublicKey + groupId.toByteArray())
        val n = ((d[0].toInt() and 0xff) shl 16 or (d[1].toInt() and 0xff shl 8) or (d[2].toInt() and 0xff)) % 10000
        return "%04d".format(n)
    }

    private val INVITE_AAD = "siagamesh-undangan-1".toByteArray()

    private fun inviteKey(shared: ByteArray, inviterPub: ByteArray, inviteePub: ByteArray): ByteArray =
        Hkdf.sha256(shared, INVITE_AAD, inviterPub + inviteePub, GroupCrypto.KEY_BYTES)
}
