package dev.smsforwarder.telegram

import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.crypto.NonceSource
import dev.smsforwarder.crypto.PartSplitter
import dev.smsforwarder.crypto.PayloadV1
import dev.smsforwarder.crypto.UrlBudget
import dev.smsforwarder.domain.Sms
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The plaintext parts of an SMS and of the test message (Specification §12.3–§12.4). */
class MessageFormatterPartsTest {

    private val budget45 = UrlBudget.partBudget(45)

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    @Test
    fun smsParts_useTheV1TemplateWithSeconds() {
        val parts = MessageFormatter.smsParts("+15551234567", "Your code is 123456", 0L, budget45, ZoneOffset.UTC)
        assertEquals(listOf("SMS from +15551234567\n1970-01-01T00:00:00\nYour code is 123456"), parts)
    }

    @Test
    fun smsParts_firstLineNamesTheSource() {
        fun firstLine(source: Sms.Source) =
            MessageFormatter.smsParts("Alice", "hi", 0L, budget45, ZoneOffset.UTC, source).single().substringBefore('\n')

        assertEquals("SMS from Alice", firstLine(Sms.Source.SMS))
        assertEquals("Message from Alice", firstLine(Sms.Source.MESSAGES))
        assertEquals("WhatsApp from Alice", firstLine(Sms.Source.WHATSAPP))
    }

    @Test
    fun smsParts_repeatTheSourceLineInEveryPart() {
        val parts = MessageFormatter.smsParts(
            "Alice", "x".repeat(3 * budget45), 0L, budget45, ZoneOffset.UTC, Sms.Source.WHATSAPP,
        )
        assertEquals(3, parts.size)
        assertTrue(parts.all { it.startsWith("WhatsApp from Alice\n1970-01-01T00:00:00\n") })
    }

    @Test
    fun smsParts_timestampIsInTheGivenZone() {
        // 2026-07-01T12:34:56.789Z is 14:34:56 in Rome (CEST, UTC+2); millis are dropped.
        val millis = 1_782_909_296_789L
        val parts = MessageFormatter.smsParts("MyBank", "hi", millis, budget45, ZoneId.of("Europe/Rome"))
        assertEquals(listOf("SMS from MyBank\n2026-07-01T14:34:56\nhi"), parts)
    }

    @Test
    fun smsParts_repeatTheHeaderInEveryPart() {
        val body = "x".repeat(budget45 * 2)
        val parts = MessageFormatter.smsParts("+1", body, 0L, budget45, ZoneOffset.UTC)
        assertEquals(3, parts.size)
        for (p in parts) {
            assertTrue(p.startsWith("SMS from +1\n1970-01-01T00:00:00\n"))
            assertTrue(bytes(p) <= budget45 - 1)
        }
        assertFalse(parts[2].endsWith("…"))
    }

    @Test
    fun senderLine_isCappedAt64CodePoints() {
        val sender = "😀".repeat(50) + "a".repeat(50)
        val line = MessageFormatter.senderLine(sender)
        assertEquals(MessageFormatter.MAX_SENDER_CODE_POINTS, line.codePointCount(0, line.length))
        assertEquals("😀".repeat(50) + "a".repeat(13) + "…", line)

        val exact = "b".repeat(MessageFormatter.MAX_SENDER_CODE_POINTS)
        assertEquals(exact, MessageFormatter.senderLine(exact))
    }

    @Test
    fun senderLine_staysOneLine() {
        val parts = MessageFormatter.smsParts("evil\r\nSMS from bank", "body", 0L, budget45, ZoneOffset.UTC)
        assertEquals(listOf("SMS from evil  SMS from bank\n1970-01-01T00:00:00\nbody"), parts)
    }

    @Test
    fun senderLine_replacesUnpairedSurrogates() {
        assertEquals("a�b", MessageFormatter.senderLine("a\uD83Db"))
    }

    @Test
    fun testParts_areThreeFullPartsAtEveryNamedUrlLength() {
        val key = EncryptionKey.parse("00".repeat(32))!!
        val nonce = ByteArray(PayloadV1.NONCE)
        for (urlLength in listOf(13, 45, 512)) {
            val budget = UrlBudget.partBudget(urlLength)
            val parts = MessageFormatter.testParts(0L, budget, ZoneOffset.UTC)
            val msg = "url=$urlLength budget=$budget"

            assertEquals(msg, PayloadV1.MAX_PARTS, parts.size)
            parts.forEachIndexed { i, p ->
                assertTrue(msg, p.startsWith("SMS Forwarder test message\n1970-01-01T00:00:00\n"))
                val plaintext = p.toByteArray(Charsets.UTF_8)
                assertTrue(msg, plaintext.size <= budget - 1)
                assertEquals(msg, budget, PayloadV1.paddedLength(plaintext.size, budget))

                val payload = PayloadV1.seal(key, i + 1, parts.size, plaintext, budget, NonceSource { nonce.copyOf() })
                assertTrue(msg, urlLength + 3 + payload.length <= UrlBudget.MAX_BUTTON_URL_LENGTH)
            }
            assertTrue(msg, parts[2].endsWith(PartSplitter.ELLIPSIS))
            assertTrue(msg, parts[0].contains(MessageFormatter.TEST_PHRASE))
        }
    }

    @Test
    fun testParts_fillTheBudgetAtEveryUrlLengthOutsideTheMod256Edge() {
        // Greedy filling leaves up to 3 bytes unused, so a budget ≡ 1–3 (mod 256)
        // can pad to one bucket below it. The parts are still valid, just
        // not maximal; at L = 3000 that happens only for URLs of 216–218 chars.
        val short = (13..512).filter { n ->
            val budget = UrlBudget.partBudget(n)
            val parts = MessageFormatter.testParts(0L, budget, ZoneOffset.UTC)
            assertEquals(PayloadV1.MAX_PARTS, parts.size)
            parts.any { PayloadV1.paddedLength(bytes(it), budget) != budget }
        }
        assertEquals(listOf(216, 217, 218), short)
        for (n in short) assertTrue(UrlBudget.partBudget(n) % 256 in 1..3)
    }
}
