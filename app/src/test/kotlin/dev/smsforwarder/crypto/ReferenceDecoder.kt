package dev.smsforwarder.crypto

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Test-only v1 decoder (the forwarder never decrypts). It applies the error
 * codes in the fixed check order of Specification §12.5, strictly, so the
 * Kotlin side proves every vector means what it claims.
 */
object ReferenceDecoder {

    sealed interface Result
    data class Ok(val part: Int, val parts: Int, val text: String) : Result
    data class Err(val code: String) : Result

    private val ALPHABET = Regex("^[A-Za-z0-9_-]+$")

    fun decode(payload: String, key: EncryptionKey): Result {
        // 1. badBase64. java.util.Base64's URL decoder alone is lenient about
        // trailing bits, so compare against the canonical re-encoding.
        if (!ALPHABET.matches(payload) || payload.length % 4 == 1) return Err("badBase64")
        val bytes = try {
            Base64.getUrlDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            return Err("badBase64")
        }
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != payload) return Err("badBase64")
        // 2. unknownVersion
        if (bytes[0] != PayloadV1.VERSION) return Err("unknownVersion")
        // 3. tooShort
        if (bytes.size < PayloadV1.OVERHEAD + 1) return Err("tooShort")
        // 4. badPart
        val part = bytes[5].toInt() and 0xff
        val parts = bytes[6].toInt() and 0xff
        if (!(part >= 1 && part <= parts && parts <= PayloadV1.MAX_PARTS)) return Err("badPart")
        // 5. keyMismatch
        if (!bytes.copyOfRange(1, 5).contentEquals(key.idBytes)) return Err("keyMismatch")
        // 6. authFailed
        val header = bytes.copyOfRange(0, PayloadV1.HEADER)
        val nonce = bytes.copyOfRange(PayloadV1.HEADER, PayloadV1.HEADER + PayloadV1.NONCE)
        val padded = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key.secretKey(), GCMParameterSpec(PayloadV1.TAG * 8, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(bytes, PayloadV1.HEADER + PayloadV1.NONCE, bytes.size - PayloadV1.HEADER - PayloadV1.NONCE)
        } catch (e: AEADBadTagException) {
            return Err("authFailed")
        }
        // 7. badPadding: strip trailing 0x00, then require the 0x80 marker.
        var end = padded.size
        while (end > 0 && padded[end - 1] == 0.toByte()) end--
        if (end == 0 || padded[end - 1] != 0x80.toByte()) return Err("badPadding")
        // 8. badUtf8
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(padded, 0, end - 1))
                .toString()
        } catch (e: CharacterCodingException) {
            return Err("badUtf8")
        }
        return Ok(part, parts, text)
    }
}
