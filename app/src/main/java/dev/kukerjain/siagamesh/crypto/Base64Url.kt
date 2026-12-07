package dev.kukerjain.siagamesh.crypto

/**
 * Base64 URL-safe tanpa padding. Ditulis sendiri karena java.util.Base64 baru ada di Android 8
 * (minSdk kita 24) dan android.util.Base64 tidak ada di tes JVM.
 */
object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val reverse = IntArray(128) { -1 }.also { t -> ALPHABET.forEachIndexed { i, c -> t[c.code] = i } }

    fun encode(data: ByteArray): String {
        val sb = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < data.size) {
            val n = (data[i].toInt() and 0xff shl 16) or (data[i + 1].toInt() and 0xff shl 8) or (data[i + 2].toInt() and 0xff)
            sb.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
                .append(ALPHABET[n shr 6 and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = data[i].toInt() and 0xff shl 16
                sb.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
            }
            2 -> {
                val n = (data[i].toInt() and 0xff shl 16) or (data[i + 1].toInt() and 0xff shl 8)
                sb.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63])
            }
        }
        return sb.toString()
    }

    /** @return bytes, atau null bila [text] mengandung karakter di luar alfabet atau panjangnya mustahil. */
    fun decode(text: String): ByteArray? {
        if (text.length % 4 == 1) return null
        val values = IntArray(text.length)
        for (i in text.indices) {
            val c = text[i].code
            val v = if (c < 128) reverse[c] else -1
            if (v < 0) return null
            values[i] = v
        }
        val out = ByteArray(text.length * 3 / 4)
        var o = 0
        var i = 0
        while (i + 3 < values.size) {
            val n = (values[i] shl 18) or (values[i + 1] shl 12) or (values[i + 2] shl 6) or values[i + 3]
            out[o++] = (n shr 16).toByte(); out[o++] = (n shr 8).toByte(); out[o++] = n.toByte()
            i += 4
        }
        when (values.size - i) {
            2 -> out[o++] = (((values[i] shl 18) or (values[i + 1] shl 12)) shr 16).toByte()
            3 -> {
                val n = (values[i] shl 18) or (values[i + 1] shl 12) or (values[i + 2] shl 6)
                out[o++] = (n shr 16).toByte(); out[o++] = (n shr 8).toByte()
            }
        }
        return out
    }
}
