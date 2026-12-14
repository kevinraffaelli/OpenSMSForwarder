package dev.smsforwarder.notify

import java.security.MessageDigest

/**
 * Keeps an SMS and the messaging app's notification about it from both being
 * forwarded (Specification §14.4). The SMS path and the notification path
 * each leave a mark here, and each takes the other's mark, once, when the
 * same text comes its way.
 *
 * It holds SHA-256 fingerprints of the start of the text, never the text, in
 * memory only (Specification §8). Marks expire and both lists are bounded.
 *
 * Pure JVM with an injected clock, so it is tested on the host.
 */
class RecentMessages(private val now: () -> Long = System::currentTimeMillis) {

    private class Mark(val fingerprint: String, val atMillis: Long)

    private val smsSeen = ArrayDeque<Mark>()
    private val claimed = ArrayDeque<Mark>()

    /** The SMS path saw a message with this text. */
    @Synchronized
    fun noteSms(body: String) = add(smsSeen, body)

    /**
     * The notification path asks whether the SMS path already saw this text
     * in the last [SMS_WINDOW_MS]. True uses that mark up.
     */
    @Synchronized
    fun takeSms(body: String): Boolean = take(smsSeen, body, SMS_WINDOW_MS)

    /** The notification path is about to forward a message with this text. */
    @Synchronized
    fun claim(body: String) = add(claimed, body)

    /**
     * The SMS path asks whether the notification path already took this text
     * in the last [CLAIM_WINDOW_MS]. True uses that mark up.
     */
    @Synchronized
    fun takeClaim(body: String): Boolean = take(claimed, body, CLAIM_WINDOW_MS)

    private fun add(marks: ArrayDeque<Mark>, body: String) {
        marks.addLast(Mark(fingerprint(body), now()))
        while (marks.size > MAX_MARKS) marks.removeFirst()
    }

    private fun take(marks: ArrayDeque<Mark>, body: String, windowMillis: Long): Boolean {
        val time = now()
        marks.removeAll { time - it.atMillis > windowMillis }
        val wanted = fingerprint(body)
        val index = marks.indexOfFirst { it.fingerprint == wanted }
        if (index < 0) return false
        marks.removeAt(index)
        return true
    }

    companion object {
        /** An SMS and its notification arrive seconds apart; ten minutes is generous. */
        const val SMS_WINDOW_MS = 10 * 60 * 1000L

        /**
         * Android 17 can hand over an SMS three hours after the messaging app
         * showed it (Specification §14.4), so a claim outlives that.
         */
        const val CLAIM_WINDOW_MS = 4 * 60 * 60 * 1000L

        /** Marks kept per list. */
        const val MAX_MARKS = 64

        /** Code points of the normalised text that make up the fingerprint. */
        const val FINGERPRINT_CODE_POINTS = 128

        private val WHITESPACE = Regex("\\s+")

        /**
         * SHA-256 of the first [FINGERPRINT_CODE_POINTS] code points, with
         * whitespace runs collapsed: a notification may cut a long text and
         * lay out its line breaks differently from the SMS.
         */
        internal fun fingerprint(body: String): String {
            val normalised = body.trim().replace(WHITESPACE, " ")
            val count = normalised.codePointCount(0, normalised.length)
            val head = if (count <= FINGERPRINT_CODE_POINTS) {
                normalised
            } else {
                normalised.substring(0, normalised.offsetByCodePoints(0, FINGERPRINT_CODE_POINTS))
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(head.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
