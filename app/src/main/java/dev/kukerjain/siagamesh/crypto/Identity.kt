package dev.kukerjain.siagamesh.crypto

import dev.kukerjain.siagamesh.storage.KeyValueStorage
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Identitas kriptografis perangkat: key pair ECDH P-256 yang dibuat sekali saat first launch.
 * Private key hanya disimpan di penyimpanan privat app dan tidak pernah dikirim.
 * Public key (65 byte, format X9.62 tak terkompresi) ikut di invite grup dan hello.
 */
class Identity(private val storage: KeyValueStorage) {

    /** Public key 65 byte. Dibuat dan disimpan saat pertama kali diminta. */
    val publicKey: ByteArray
        @Synchronized get() {
            val saved = storage.getString(KEY_PUBLIC)?.let(Base64Url::decode)
            if (saved != null && IdentityKeys.isValidPublicKey(saved) && storage.getString(KEY_PRIVATE) != null) {
                return saved
            }
            val pair = IdentityKeys.generate()
            // Private dulu: bila gagal di tengah, public lama tidak dianggap valid lagi.
            storage.putString(KEY_PRIVATE, Base64Url.encode(pair.privatePkcs8))
            storage.putString(KEY_PUBLIC, Base64Url.encode(pair.publicKey))
            return pair.publicKey
        }

    private companion object {
        const val KEY_PUBLIC = "identity_public"
        const val KEY_PRIVATE = "identity_private"
    }
}

object IdentityKeys {
    const val PUBLIC_BYTES = 65
    private const val COORD_BYTES = 32

    class KeyMaterial(val publicKey: ByteArray, val privatePkcs8: ByteArray)

    fun generate(): KeyMaterial {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        val kp = gen.generateKeyPair()
        return KeyMaterial(encodePoint(kp.public as ECPublicKey), kp.private.encoded)
    }

    /** 0x04 || X (32 byte) || Y (32 byte). */
    fun encodePoint(key: ECPublicKey): ByteArray {
        val out = ByteArray(PUBLIC_BYTES)
        out[0] = 0x04
        fixed(key.w.affineX).copyInto(out, 1)
        fixed(key.w.affineY).copyInto(out, 1 + COORD_BYTES)
        return out
    }

    /** Pemeriksaan bentuk saja (panjang + penanda), bukan keanggotaan di kurva. */
    fun isValidPublicKey(bytes: ByteArray): Boolean = bytes.size == PUBLIC_BYTES && bytes[0].toInt() == 0x04

    private fun fixed(v: BigInteger): ByteArray {
        val raw = v.toByteArray() // bisa berawalan 0x00 atau lebih pendek dari 32
        return when {
            raw.size == COORD_BYTES -> raw
            raw.size > COORD_BYTES -> raw.copyOfRange(raw.size - COORD_BYTES, raw.size)
            else -> ByteArray(COORD_BYTES - raw.size) + raw
        }
    }
}
