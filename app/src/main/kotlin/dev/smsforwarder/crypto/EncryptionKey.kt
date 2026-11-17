package dev.smsforwarder.crypto

import java.security.MessageDigest
import javax.crypto.spec.SecretKeySpec

/**
 * The owner's AES-256 key (Specification §12.1).
 *
 * Deliberately not a data class: `toString()` shows only the key ID, so the
 * key can't leak through logs, exception messages or string templates.
 */
class EncryptionKey private constructor(private val bytes: ByteArray) {

    /** The key as 64 lowercase hex digits, the stored form (Specification §12.1, §8). */
    val hex: String get() = toHex(bytes)

    /** First 4 bytes of SHA-256 over the 32 raw key bytes (Specification §12.1). */
    internal val idBytes: ByteArray
        get() = idBytesStore.copyOf()

    private val idBytesStore: ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes).copyOfRange(0, ID_BYTES)

    /** The key ID as 8 lowercase hex digits (Specification §12.1). */
    val id: String = toHex(idBytesStore)

    internal fun secretKey(): SecretKeySpec = SecretKeySpec(bytes, "AES")

    override fun toString(): String = "EncryptionKey(id=$id)"

    companion object {
        const val KEY_BYTES = 32
        const val ID_BYTES = 4

        /**
         * Parses a key typed by the owner (Specification §12.1): ASCII space,
         * tab, CR, LF and `-` are ignored, case doesn't matter, and exactly 64
         * ASCII hex digits must remain. Returns null for anything else.
         */
        fun parse(input: String): EncryptionKey? {
            val digits = StringBuilder(KEY_BYTES * 2)
            for (c in input) {
                when (c) {
                    ' ', '\t', '\r', '\n', '-' -> Unit
                    else -> digits.append(c)
                }
            }
            if (digits.length != KEY_BYTES * 2) return null
            val bytes = ByteArray(KEY_BYTES)
            for (i in 0 until KEY_BYTES) {
                // Explicit ASCII check: Character.digit and digitToInt accept
                // fullwidth and other non-ASCII digits.
                val hi = hexValue(digits[2 * i])
                val lo = hexValue(digits[2 * i + 1])
                if (hi < 0 || lo < 0) return null
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return EncryptionKey(bytes)
        }

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private const val HEX = "0123456789abcdef"

        private fun toHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xff
                out[2 * i] = HEX[v ushr 4]
                out[2 * i + 1] = HEX[v and 0x0f]
            }
            return String(out)
        }
    }
}
