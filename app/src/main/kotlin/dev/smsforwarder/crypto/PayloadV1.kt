package dev.smsforwarder.crypto

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * The v1 payload format (Specification §12.2). v1 is permanent: the
 * unattended forwarder can't be updated, so this encoding must never change
 * (AGENTS.md). `testvectors/crypto-v1.json` pins it (Specification §12.5).
 *
 * ```
 * header  = 0x01 ‖ keyId (4) ‖ part (1) ‖ parts (1)
 * payload = header ‖ nonce (12) ‖ AES-256-GCM(key, nonce, padded, aad = header)
 * ```
 *
 * encoded as base64url without padding.
 */
object PayloadV1 {
    const val VERSION: Byte = 0x01
    const val HEADER = 7
    const val NONCE = 12
    const val TAG = 16
    const val OVERHEAD = HEADER + NONCE + TAG
    const val MAX_PARTS = 3

    private const val TAG_BITS = TAG * 8
    private const val BUCKET = 256
    private const val PAD_MARKER: Byte = 0x80.toByte()

    /**
     * Padded plaintext size: `min(roundUp(len + 1, 256), budget)`
     * (Specification §12.2).
     */
    fun paddedLength(len: Int, budget: Int): Int {
        val withMarker = len + 1
        val rounded = (withMarker + BUCKET - 1) / BUCKET * BUCKET
        return minOf(rounded, budget)
    }

    /**
     * Encrypts one part (Specification §12.2). [budget] is the part budget of
     * Specification §12.4 ([UrlBudget.partBudget]); [plaintext] must leave
     * room for the `0x80` marker. Exception messages never include content.
     */
    fun seal(
        key: EncryptionKey,
        part: Int,
        parts: Int,
        plaintext: ByteArray,
        budget: Int,
        nonces: NonceSource = SecureRandomNonceSource,
    ): String {
        require(parts in 1..MAX_PARTS) { "parts out of range" }
        require(part in 1..parts) { "part out of range" }
        require(plaintext.size <= budget - 1) { "plaintext exceeds part budget" }
        val nonce = nonces.next()
        require(nonce.size == NONCE) { "nonce must be $NONCE bytes" }

        val header = ByteArray(HEADER)
        header[0] = VERSION
        key.idBytes.copyInto(header, destinationOffset = 1)
        header[5] = part.toByte()
        header[6] = parts.toByte()

        // Trailing bytes stay 0x00 (Specification §12.2 padding).
        val padded = ByteArray(paddedLength(plaintext.size, budget))
        plaintext.copyInto(padded)
        padded[plaintext.size] = PAD_MARKER

        // A new Cipher per call: re-initializing a GCM cipher with the same
        // key and IV throws, and fixed test nonces would hit that.
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key.secretKey(), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(header)
        val sealed = cipher.doFinal(padded) // ciphertext ‖ 128-bit tag
        padded.fill(0)

        val payload = ByteArray(HEADER + NONCE + sealed.size)
        header.copyInto(payload)
        nonce.copyInto(payload, destinationOffset = HEADER)
        sealed.copyInto(payload, destinationOffset = HEADER + NONCE)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
    }
}
