package dev.smsforwarder.telegram

import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.crypto.NonceSource
import dev.smsforwarder.crypto.ReferenceDecoder
import dev.smsforwarder.crypto.UrlBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** Specification §3, §12.2, §12.4, §13.2. */
class EncryptedMessageBuilderTest {

    private val key = EncryptionKey.parse("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")!!
    private val url = miniAppUrl("https://example.com/sms/")

    private fun miniAppUrl(value: String) = (MiniAppUrl.validate(value) as MiniAppUrl.Validation.Valid).url

    /** A different, predictable nonce for every part. */
    private fun countingNonces() = object : NonceSource {
        private var n = 0
        override fun next() = ByteArray(12) { i -> if (i == 11) (++n).toByte() else 0x55 }
    }

    private fun payloadOf(button: TelegramClient.WebAppButton, url: MiniAppUrl): String {
        val prefix = url.value + "#m="
        assertTrue(button.url.startsWith(prefix))
        return button.url.removePrefix(prefix)
    }

    @Test
    fun singlePart_isLabelledRead_andDecrypts() {
        val parts = MessageFormatter.smsParts("+15551234567", "Your code is 123456", 0L, UrlBudget.partBudget(url.value), ZoneOffset.UTC)

        val buttons = EncryptedMessageBuilder.build(parts, key, url)

        assertEquals(listOf("Read"), buttons.map { it.text })
        assertEquals(
            ReferenceDecoder.Ok(1, 1, "SMS from +15551234567\n1970-01-01T00:00:00\nYour code is 123456"),
            ReferenceDecoder.decode(payloadOf(buttons[0], url), key),
        )
    }

    @Test
    fun threeParts_areLabelledPart1To3_andDecryptInOrder() {
        val parts = MessageFormatter.testParts(0L, UrlBudget.partBudget(url.value), ZoneOffset.UTC)
        assertEquals(3, parts.size)

        val buttons = EncryptedMessageBuilder.build(parts, key, url)

        assertEquals(listOf("Part 1", "Part 2", "Part 3"), buttons.map { it.text })
        buttons.forEachIndexed { i, button ->
            assertEquals(ReferenceDecoder.Ok(i + 1, 3, parts[i]), ReferenceDecoder.decode(payloadOf(button, url), key))
        }
    }

    @Test
    fun twoParts_areLabelledPart1And2() {
        val budget = UrlBudget.partBudget(url.value)
        val parts = MessageFormatter.smsParts("Bank", "x".repeat(budget), 0L, budget, ZoneOffset.UTC)
        assertEquals(2, parts.size)

        val buttons = EncryptedMessageBuilder.build(parts, key, url)

        assertEquals(listOf("Part 1", "Part 2"), buttons.map { it.text })
        buttons.forEachIndexed { i, button ->
            assertEquals(ReferenceDecoder.Ok(i + 1, 2, parts[i]), ReferenceDecoder.decode(payloadOf(button, url), key))
        }
    }

    @Test
    fun everyUrlFitsTheLimit_forEveryUrlLength() {
        // The largest message (the full test message) at every allowed URL length.
        val lengths = (13..MiniAppUrl.MAX_LENGTH)
        for (length in lengths) {
            val u = miniAppUrl("https://a.io/" + "p".repeat(length - 13))
            assertEquals(length, u.value.length)
            val parts = MessageFormatter.testParts(0L, UrlBudget.partBudget(u.value), ZoneOffset.UTC)

            val buttons = EncryptedMessageBuilder.build(parts, key, u, countingNonces())

            assertEquals(3, buttons.size)
            for (b in buttons) assertTrue("length $length", b.url.length <= UrlBudget.MAX_BUTTON_URL_LENGTH)
            assertTrue(buttons.sumOf { it.url.length } <= UrlBudget.MAX_MARKUP_URL_CHARS)
        }
    }

    @Test
    fun fixedNonces_giveDeterministicUrls() {
        val parts = MessageFormatter.testParts(0L, UrlBudget.partBudget(url.value), ZoneOffset.UTC)

        val first = EncryptedMessageBuilder.build(parts, key, url, countingNonces())
        val second = EncryptedMessageBuilder.build(parts, key, url, countingNonces())

        assertEquals(first, second)
        // The counting source gives each part its own nonce.
        assertEquals(3, first.map { it.url }.toSet().size)
    }

    @Test
    fun defaultNonces_differEverySend() {
        val parts = listOf("SMS from A\n1970-01-01T00:00:00\nsame")

        val a = EncryptedMessageBuilder.build(parts, key, url)
        val b = EncryptedMessageBuilder.build(parts, key, url)

        assertNotEquals(a, b)
    }

    @Test
    fun rejectsZeroOrMoreThanThreeParts() {
        assertThrows(IllegalArgumentException::class.java) { EncryptedMessageBuilder.build(emptyList(), key, url) }
        assertThrows(IllegalArgumentException::class.java) {
            EncryptedMessageBuilder.build(List(4) { "x" }, key, url)
        }
    }

    @Test
    fun partOverTheBudget_isRefused() {
        val tooBig = "x".repeat(UrlBudget.partBudget(url.value))

        assertThrows(IllegalArgumentException::class.java) { EncryptedMessageBuilder.build(listOf(tooBig), key, url) }
    }
}
