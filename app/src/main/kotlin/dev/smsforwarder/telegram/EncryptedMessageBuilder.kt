package dev.smsforwarder.telegram

import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.crypto.NonceSource
import dev.smsforwarder.crypto.PayloadV1
import dev.smsforwarder.crypto.SecureRandomNonceSource
import dev.smsforwarder.crypto.UrlBudget
import dev.smsforwarder.telegram.TelegramClient.WebAppButton

/**
 * Turns plaintext parts into the `web_app` buttons of one encrypted message
 * (Specification §3, §12.2, §12.4, §13.2). Pure: no I/O.
 */
object EncryptedMessageBuilder {

    /** `#m=` between the Mini App URL and the payload (Specification §13.2). */
    const val FRAGMENT_PREFIX = "#m="

    /**
     * Seals each of [parts] (from `MessageFormatter.smsParts` / `testParts`,
     * so each fits the part budget of [miniAppUrl]) and returns one button per
     * part: labelled "Read" for a single part, otherwise "Part 1" to "Part 3",
     * with the URL `<miniapp_url>#m=<payload>`.
     */
    fun build(
        parts: List<String>,
        key: EncryptionKey,
        miniAppUrl: MiniAppUrl,
        nonces: NonceSource = SecureRandomNonceSource,
    ): List<WebAppButton> {
        require(parts.size in 1..PayloadV1.MAX_PARTS) { "1 to ${PayloadV1.MAX_PARTS} parts" }
        val budget = UrlBudget.partBudget(miniAppUrl.value)
        return parts.mapIndexed { index, part ->
            val plaintext = part.toByteArray(Charsets.UTF_8)
            val payload = try {
                PayloadV1.seal(key, index + 1, parts.size, plaintext, budget, nonces)
            } finally {
                plaintext.fill(0)
            }
            val url = miniAppUrl.value + FRAGMENT_PREFIX + payload
            // Specification §12.4: no button URL may exceed L.
            check(url.length <= UrlBudget.MAX_BUTTON_URL_LENGTH) { "button URL over the limit" }
            WebAppButton(text = labelFor(index + 1, parts.size), url = url)
        }
    }

    /** "Read" for a single part, otherwise "Part N" (Specification §3). */
    fun labelFor(part: Int, parts: Int): String = if (parts == 1) "Read" else "Part $part"
}
