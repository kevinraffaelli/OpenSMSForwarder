package dev.smsforwarder.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared v1 vectors (Specification §12.5). Assertion messages name the
 * vector only; they never print key material or plaintext.
 */
class PayloadV1VectorTest {

    @Test
    fun vectorsArePresent() {
        assertTrue(CryptoVectors.valid.size >= 10)
        assertTrue(CryptoVectors.invalid.size >= 20)
    }

    @Test
    fun seal_reproducesEveryValidPayload() {
        for (v in CryptoVectors.valid) {
            val nonce = hexToBytes(v.nonceHex)
            val plaintext = hexToBytes(v.plaintextHex)
            assertTrue(
                "${v.name}: plaintextHex is the UTF-8 of plaintext",
                plaintext.contentEquals(v.plaintext.encodeToByteArray()),
            )
            assertEquals("${v.name}: paddedLength", v.paddedLength, PayloadV1.paddedLength(plaintext.size, v.budget))
            val payload = PayloadV1.seal(
                key = CryptoVectors.key(v.key),
                part = v.part,
                parts = v.parts,
                plaintext = plaintext,
                budget = v.budget,
                nonces = { nonce.copyOf() },
            )
            assertTrue("${v.name}: payload differs", payload == v.payload)
            val raw = java.util.Base64.getUrlDecoder().decode(payload)
            assertArrayEquals("${v.name}: header", hexToBytes(v.headerHex), raw.copyOfRange(0, PayloadV1.HEADER))
            assertEquals("${v.name}: size", PayloadV1.OVERHEAD + v.paddedLength, raw.size)
        }
    }

    @Test
    fun referenceDecoder_opensEveryValidPayload() {
        for (v in CryptoVectors.valid) {
            val result = ReferenceDecoder.decode(v.payload, CryptoVectors.key(v.key))
            assertTrue("${v.name}: not decoded", result is ReferenceDecoder.Ok)
            result as ReferenceDecoder.Ok
            assertEquals("${v.name}: part", v.part, result.part)
            assertEquals("${v.name}: parts", v.parts, result.parts)
            assertTrue("${v.name}: plaintext differs", result.text == v.plaintext)
        }
    }

    @Test
    fun referenceDecoder_givesTheExpectedCodeForEveryInvalidPayload() {
        for (v in CryptoVectors.invalid) {
            val result = ReferenceDecoder.decode(v.payload, CryptoVectors.key(v.key))
            assertEquals(v.name, ReferenceDecoder.Err(v.error), result)
        }
    }

    @Test
    fun everyErrorCodeIsCoveredAndMapped() {
        val codes = CryptoVectors.invalid.map { it.error }.toSet()
        assertEquals(CryptoVectors.errorOrder.toSet(), codes)
        assertEquals(
            listOf("badBase64", "unknownVersion", "tooShort", "badPart", "keyMismatch", "authFailed", "badPadding", "badUtf8"),
            CryptoVectors.errorOrder,
        )
        assertEquals(codes, CryptoVectors.errorMessages.keys)
        assertEquals("No key for ID {keyId} on this phone", CryptoVectors.errorMessages["keyMismatch"])
    }

    @Test
    fun everyValidPayloadFitsItsButtonUrl() {
        val urlLengthForBudget = CryptoVectors.budgets
            .filter { it.maxUrl == UrlBudget.MAX_BUTTON_URL_LENGTH }
            .associate { it.budget to it.urlLength }
        for (v in CryptoVectors.valid) {
            val urlLength = urlLengthForBudget[v.budget] ?: error("${v.name}: budget not in the budgets table")
            assertTrue(v.name, urlLength + 3 + v.payload.length <= UrlBudget.MAX_BUTTON_URL_LENGTH)
        }
    }
}
