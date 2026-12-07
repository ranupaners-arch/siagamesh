package dev.kukerjain.siagamesh.crypto

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM dengan channel key grup. Format keluaran: nonce (12 byte) + ciphertext + tag (16 byte).
 * Nonce acak 96-bit per pesan; aman untuk jumlah pesan sebuah grup RT.
 */
object GroupCrypto {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    /** Tambahan ukuran dibanding plaintext. */
    const val OVERHEAD = NONCE_BYTES + TAG_BYTES

    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    /** [aad] ikut diautentikasi (tidak dienkripsi): ubah satu byte saja dan [open] gagal. */
    fun seal(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "Channel key harus $KEY_BYTES byte" }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plaintext)
    }

    /** @return plaintext, atau null bila kunci salah, data/aad berubah, atau data terlalu pendek. */
    fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (key.size != KEY_BYTES || sealed.size < OVERHEAD) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BYTES * 8, sealed, 0, NONCE_BYTES),
            )
            cipher.updateAAD(aad)
            cipher.doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    private const val TRANSFORM = "AES/GCM/NoPadding"
}
