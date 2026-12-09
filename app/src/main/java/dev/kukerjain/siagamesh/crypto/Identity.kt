package dev.kukerjain.siagamesh.crypto

import dev.kukerjain.siagamesh.storage.KeyValueStorage
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.KeyAgreement

/**
 * Identitas kriptografis perangkat: key pair P-256 yang dibuat sekali saat first launch.
 * Dipakai untuk tanda tangan ECDSA (SOS publik, hello publik, undangan) dan ECDH (undangan grup).
 * Private key hanya disimpan di penyimpanan privat app dan tidak pernah dikirim.
 * Public key (65 byte, format X9.62 tak terkompresi) ikut di paket publik dan undangan.
 */
class Identity(private val storage: KeyValueStorage) {

    private var cachedPrivate: PrivateKey? = null

    /** Public key 65 byte. Dibuat dan disimpan saat pertama kali diminta. */
    val publicKey: ByteArray
        @Synchronized get() {
            val saved = storage.getString(KEY_PUBLIC)?.let(Base64Url::decode)
            val savedPrivate = storage.getString(KEY_PRIVATE)?.let(Base64Url::decode)
            if (saved != null && savedPrivate != null && IdentityKeys.isValidPublicKey(saved)) {
                return saved
            }
            val pair = IdentityKeys.generate()
            // Private dulu: bila gagal di tengah, public lama tidak dianggap valid lagi.
            storage.putString(KEY_PRIVATE, Base64Url.encode(pair.privatePkcs8))
            storage.putString(KEY_PUBLIC, Base64Url.encode(pair.publicKey))
            cachedPrivate = null
            return pair.publicKey
        }

    /** 8 byte pertama SHA-256 public key, untuk ditampilkan agar orang bisa membedakan nama kembar. */
    val fingerprint: String get() = IdentityKeys.fingerprint(publicKey)

    @Synchronized
    private fun privateKey(): PrivateKey {
        cachedPrivate?.let { return it }
        publicKey // pastikan key pair ada
        val pkcs8 = storage.getString(KEY_PRIVATE)?.let(Base64Url::decode)
            ?: throw GeneralSecurityException("Private key hilang")
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        cachedPrivate = key
        return key
    }

    /** Tanda tangan ECDSA-SHA256, format mentah r‖s 64 byte. */
    fun sign(data: ByteArray): ByteArray {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(privateKey())
        s.update(data)
        return IdentityKeys.derToRaw(s.sign())
    }

    /**
     * Rahasia bersama ECDH (32 byte) dengan [peerPublicKey].
     * @throws GeneralSecurityException bila key peer bukan titik valid di P-256.
     */
    fun agree(peerPublicKey: ByteArray): ByteArray {
        val peer = IdentityKeys.toPublicKey(peerPublicKey)
            ?: throw GeneralSecurityException("Public key peer tidak valid")
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey())
        ka.doPhase(peer, true)
        return ka.generateSecret()
    }

    private companion object {
        const val KEY_PUBLIC = "identity_public"
        const val KEY_PRIVATE = "identity_private"
    }
}

object IdentityKeys {
    const val PUBLIC_BYTES = 65
    const val SIGNATURE_BYTES = 64
    private const val COORD_BYTES = 32

    class KeyMaterial(val publicKey: ByteArray, val privatePkcs8: ByteArray)

    /** Parameter kurva P-256, diambil dari provider bawaan sekali saja. */
    private val params: ECParameterSpec by lazy {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        (gen.generateKeyPair().public as ECPublicKey).params
    }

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

    /** Pemeriksaan bentuk saja (panjang + penanda). Untuk ECDH dan verifikasi pakai [toPublicKey]. */
    fun isValidPublicKey(bytes: ByteArray): Boolean = bytes.size == PUBLIC_BYTES && bytes[0].toInt() == 0x04

    /**
     * Ubah 65 byte jadi PublicKey. Titik diperiksa benar-benar ada di kurva P-256, supaya
     * ECDH tidak bisa dipakai untuk serangan kurva palsu (invalid-curve) yang membocorkan private key.
     */
    fun toPublicKey(bytes: ByteArray): PublicKey? {
        if (!isValidPublicKey(bytes)) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 1 + COORD_BYTES))
        val y = BigInteger(1, bytes.copyOfRange(1 + COORD_BYTES, PUBLIC_BYTES))
        if (!isOnCurve(x, y)) return null
        return try {
            KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    private fun isOnCurve(x: BigInteger, y: BigInteger): Boolean {
        val curve = params.curve
        val p = (curve.field as ECFieldFp).p
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) return false
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x).add(curve.a.multiply(x)).add(curve.b).mod(p)
        return left == right
    }

    /** @return true bila [signature] (r‖s 64 byte) sah untuk [data] dari pemilik [publicKey]. */
    fun verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != SIGNATURE_BYTES) return false
        val key = toPublicKey(publicKey) ?: return false
        return try {
            val s = Signature.getInstance("SHA256withECDSA")
            s.initVerify(key)
            s.update(data)
            s.verify(rawToDer(signature))
        } catch (e: GeneralSecurityException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /** "A1B2 C3D4": 4 byte pertama SHA-256 public key, cukup untuk dibandingkan dengan mata. */
    fun fingerprint(publicKey: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(publicKey)
        return d.copyOfRange(0, 4).joinToString("") { "%02X".format(it.toInt() and 0xff) }.chunked(4).joinToString(" ")
    }

    // ---- konversi tanda tangan ----

    /** DER (SEQUENCE{INTEGER r, INTEGER s}) → r‖s 64 byte. */
    fun derToRaw(der: ByteArray): ByteArray {
        var i = 0
        require(der[i++].toInt() == 0x30) { "Bukan DER" }
        i += if (der[i].toInt() and 0x80 != 0) 1 + (der[i].toInt() and 0x7f) else 1
        val out = ByteArray(SIGNATURE_BYTES)
        for (part in 0..1) {
            require(der[i++].toInt() == 0x02) { "Bukan INTEGER" }
            val len = der[i++].toInt() and 0xff
            val start = i
            i += len
            val value = der.copyOfRange(start, i).dropWhile { it.toInt() == 0 }.toByteArray()
            require(value.size <= COORD_BYTES) { "INTEGER terlalu panjang" }
            value.copyInto(out, part * COORD_BYTES + COORD_BYTES - value.size)
        }
        return out
    }

    /** r‖s 64 byte → DER. */
    fun rawToDer(raw: ByteArray): ByteArray {
        require(raw.size == SIGNATURE_BYTES)
        fun integer(bytes: ByteArray): ByteArray {
            var v = bytes.dropWhile { it.toInt() == 0 }.toByteArray()
            if (v.isEmpty()) v = byteArrayOf(0)
            if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val body = integer(raw.copyOfRange(0, COORD_BYTES)) + integer(raw.copyOfRange(COORD_BYTES, SIGNATURE_BYTES))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun fixed(v: BigInteger): ByteArray {
        val raw = v.toByteArray() // bisa berawalan 0x00 atau lebih pendek dari 32
        return when {
            raw.size == COORD_BYTES -> raw
            raw.size > COORD_BYTES -> raw.copyOfRange(raw.size - COORD_BYTES, raw.size)
            else -> ByteArray(COORD_BYTES - raw.size) + raw
        }
    }
}
