package dev.smsforwarder.telegram

import dev.smsforwarder.crypto.PartSplitter
import dev.smsforwarder.domain.Sms
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Renders the message into the v1 template (Specification §6 step 5, §12.3):
 *
 * ```
 * SMS from <sender>
 * <local timestamp>
 * <body>
 * ```
 *
 * The first line names where the message was read (Specification §14.3):
 * `SMS from`, `Message from` (the messaging app's notification) or
 * `WhatsApp from`.
 *
 * [smsParts] and [testParts] produce the plaintext parts that get encrypted
 * (Specification §12.3–§12.4): the two header lines repeat in every part and
 * the body is split into at most three parts by [PartSplitter]. The parts are
 * only ever sent encrypted (`EncryptedMessageBuilder`); there is no plain-text
 * rendering.
 *
 * TODO(sms-forwarder): richer, user-editable template deferred to a future
 *   spec — see Specification §11. Keep this single point of contact for the
 *   format so a richer template only needs edits here.
 */
object MessageFormatter {

    /**
     * Longest sender line, in code points (Specification §12.3), so a
     * pathological sender can't use up the part budget.
     */
    const val MAX_SENDER_CODE_POINTS = 64

    /** First line of the test message (Specification §12.3). */
    const val TEST_TITLE = "SMS Forwarder test message"

    /**
     * Repeated to fill all three parts of the test message (Specification
     * §12.3). It mixes 1- to 4-byte UTF-8 characters.
     */
    const val TEST_PHRASE = "Test ✓ é 中文 😀 — "

    /** Device-local timestamp, always with seconds (Specification §6 step 5). */
    private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT)

    /**
     * The message as 1–3 plaintext parts for the part [budget]
     * ([dev.smsforwarder.crypto.UrlBudget.partBudget]), each part starting
     * with `SMS from <sender>\n<timestamp>\n` (Specification §12.3–§12.4), or
     * with the first line of its [source] (§14.3).
     */
    fun smsParts(
        from: String,
        body: String,
        timestampMillis: Long,
        budget: Int,
        zone: ZoneId = ZoneId.systemDefault(),
        source: Sms.Source = Sms.Source.SMS,
    ): List<String> {
        val header = label(source) + " from " + senderLine(from) + "\n" + timestamp(timestampMillis, zone) + "\n"
        return PartSplitter.split(header, body, budget)
    }

    /** The first word of the header, by source (Specification §14.3). */
    internal fun label(source: Sms.Source): String = when (source) {
        Sms.Source.SMS -> "SMS"
        Sms.Source.MESSAGES -> "Message"
        Sms.Source.WHATSAPP -> "WhatsApp"
    }

    /**
     * The setup test message (Specification §4 step 5, §12.3): its filler is
     * longer than three parts, so it is always the largest message the
     * forwarder can produce: three full parts, the last ending with "…".
     */
    fun testParts(
        timestampMillis: Long,
        budget: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<String> {
        val header = TEST_TITLE + "\n" + timestamp(timestampMillis, zone) + "\n"
        val phraseBytes = PartSplitter.utf8Size(TEST_PHRASE)
        val filler = TEST_PHRASE.repeat(3 * budget / phraseBytes + 1)
        return PartSplitter.split(header, filler, budget)
    }

    private fun timestamp(timestampMillis: Long, zone: ZoneId): String =
        TIMESTAMP.format(Instant.ofEpochMilli(timestampMillis).atZone(zone))

    /**
     * The sender as one line (Specification §12.3): unpaired surrogates become
     * U+FFFD, CR and LF become spaces so the header stays two lines, and more
     * than [MAX_SENDER_CODE_POINTS] code points are cut to 63 plus "…".
     */
    internal fun senderLine(from: String): String {
        val line = PartSplitter.sanitize(from).replace('\r', ' ').replace('\n', ' ')
        val count = line.codePointCount(0, line.length)
        if (count <= MAX_SENDER_CODE_POINTS) return line
        return line.substring(0, line.offsetByCodePoints(0, MAX_SENDER_CODE_POINTS - 1)) + PartSplitter.ELLIPSIS
    }
}
