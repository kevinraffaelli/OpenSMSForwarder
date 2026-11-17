package dev.smsforwarder.crypto

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Range checks, padding and nonces of the v1 format (Specification §12.2). */
class PayloadV1Test {

    private val key = CryptoVectors.key("k1")
    private val budget = UrlBudget.partBudget(45)
    private val text = "SMS from 123\n2026-11-15T10:14:00\nhello".encodeToByteArray()
    private val fixed = ByteArray(PayloadV1.NONCE) { it.toByte() }

    private fun seal(
        part: Int = 1,
        parts: Int = 1,
        plaintext: ByteArray = text,
        budget: Int = this.budget,
        nonces: NonceSource = NonceSource { fixed.copyOf() },
    ) = PayloadV1.seal(key, part, parts, plaintext, budget, nonces)

    @Test
    fun constants() {
        assertEquals(35, PayloadV1.OVERHEAD)
        assertEquals(PayloadV1.HEADER + PayloadV1.NONCE + PayloadV1.TAG, PayloadV1.OVERHEAD)
        assertEquals(3, PayloadV1.MAX_PARTS)
        assertEquals(0x01.toByte(), PayloadV1.VERSION)
    }

    @Test
    fun partAndPartsOutOfRange_throw() {
        assertThrows(IllegalArgumentException::class.java) { seal(part = 0, parts = 1) }
        assertThrows(IllegalArgumentException::class.java) { seal(part = 2, parts = 1) }
        assertThrows(IllegalArgumentException::class.java) { seal(part = 3, parts = 2) }
        assertThrows(IllegalArgumentException::class.java) { seal(part = 1, parts = 4) }
        assertThrows(IllegalArgumentException::class.java) { seal(part = 0, parts = 0) }
        for (parts in 1..3) for (part in 1..parts) seal(part = part, parts = parts)
    }

    @Test
    fun plaintextMustLeaveRoomForTheMarker() {
        assertThrows(IllegalArgumentException::class.java) { seal(plaintext = ByteArray(budget)) }
        val raw = Base64.getUrlDecoder().decode(seal(plaintext = ByteArray(budget - 1) { 'a'.code.toByte() }))
        assertEquals(PayloadV1.OVERHEAD + budget, raw.size)
    }

    @Test
    fun exceptionMessages_holdNoContent() {
        val secret = "TOPSECRET".encodeToByteArray() + ByteArray(budget)
        val e = assertThrows(IllegalArgumentException::class.java) { seal(plaintext = secret) }
        assertFalse(e.message.orEmpty().contains("TOPSECRET"))
    }

    @Test
    fun wrongNonceSize_throws() {
        assertThrows(IllegalArgumentException::class.java) { seal(nonces = { ByteArray(11) }) }
        assertThrows(IllegalArgumentException::class.java) { seal(nonces = { ByteArray(16) }) }
    }

    @Test
    fun sameFixedNonceTwice_doesNotThrowAndIsDeterministic() {
        // A reused GCM Cipher would refuse the same key and IV twice.
        assertEquals(seal(), seal())
    }

    @Test
    fun secureRandomNonces_differBetweenCalls() {
        val a = SecureRandomNonceSource.next()
        val b = SecureRandomNonceSource.next()
        assertEquals(PayloadV1.NONCE, a.size)
        assertFalse(a.contentEquals(b))
        val p1 = PayloadV1.seal(key, 1, 1, text, budget)
        val p2 = PayloadV1.seal(key, 1, 1, text, budget)
        assertNotEquals(p1, p2)
        val n1 = Base64.getUrlDecoder().decode(p1).copyOfRange(PayloadV1.HEADER, PayloadV1.HEADER + PayloadV1.NONCE)
        val n2 = Base64.getUrlDecoder().decode(p2).copyOfRange(PayloadV1.HEADER, PayloadV1.HEADER + PayloadV1.NONCE)
        assertFalse(n1.contentEquals(n2))
    }

    @Test
    fun paddedLength_bucketsAndCap() {
        assertEquals(256, PayloadV1.paddedLength(0, 2179))
        assertEquals(256, PayloadV1.paddedLength(254, 2179))
        assertEquals(256, PayloadV1.paddedLength(255, 2179))
        assertEquals(512, PayloadV1.paddedLength(256, 2179))
        assertEquals(2048, PayloadV1.paddedLength(2047, 2179))
        assertEquals(2179, PayloadV1.paddedLength(2048, 2179))
        assertEquals(2179, PayloadV1.paddedLength(2178, 2179))
        assertEquals(100, PayloadV1.paddedLength(10, 100))
    }

    @Test
    fun output_isUnpaddedBase64Url() {
        val payload = seal()
        assertTrue(Regex("^[A-Za-z0-9_-]+$").matches(payload))
        val result = ReferenceDecoder.decode(payload, key)
        assertEquals(ReferenceDecoder.Ok(1, 1, text.decodeToString()), result)
    }
}
