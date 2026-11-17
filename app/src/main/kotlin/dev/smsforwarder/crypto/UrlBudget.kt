package dev.smsforwarder.crypto

/**
 * Button URL size budget (Specification §12.4). Every button URL is
 * `<miniapp_url>#m=<payload>` and must stay within [MAX_BUTTON_URL_LENGTH].
 */
object UrlBudget {
    /**
     * L, measured and chosen in Specification §11. It can't change after
     * install: `MAX_PARTS × L` must stay ≤ [MAX_MARKUP_URL_CHARS], under
     * Telegram's ~10 KB reply-markup limit.
     */
    const val MAX_BUTTON_URL_LENGTH = 3000

    /** Upper bound for all of one message's button URLs together (Specification §12.4). */
    const val MAX_MARKUP_URL_CHARS = 9000

    /** `#m=` before the payload (Specification §13.2). */
    private const val FRAGMENT_PREFIX = 3

    /** The part budget for the configured Mini App URL (ASCII, Specification §13.6). */
    fun partBudget(url: String): Int = partBudget(url.length)

    /**
     * `floor((L − len(url) − 3) × 3 / 4) − 35` (Specification §12.4): the
     * largest padded plaintext whose payload fits in the button URL.
     */
    fun partBudget(urlLength: Int, maxButtonUrlLength: Int = MAX_BUTTON_URL_LENGTH): Int {
        require(urlLength >= 0) { "negative URL length" }
        return (maxButtonUrlLength - urlLength - FRAGMENT_PREFIX) * 3 / 4 - PayloadV1.OVERHEAD
    }
}
