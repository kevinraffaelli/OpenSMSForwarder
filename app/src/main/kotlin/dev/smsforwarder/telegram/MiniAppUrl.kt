package dev.smsforwarder.telegram

/**
 * The Mini App URL, validated (Specification §13.6). Every button URL is
 * `<value>#m=<payload>` (§13.2), and its length is budgeted to the character
 * (§12.4), so the URL must reach Telegram's client exactly as typed:
 *
 * - lowercase `https://`, a non-empty host and a path (at least `/`): without
 *   a path Telegram adds a `/`, which pushes a full part over the URL limit;
 * - only RFC 3986 characters, and `%` only as `%XX`: anything else may be
 *   percent-encoded on the way, which also makes the URL longer;
 * - no `#` (the payload's fragment follows the URL) and at most
 *   [MAX_LENGTH] characters.
 *
 * Instances exist only through [validate].
 */
class MiniAppUrl private constructor(val value: String) {

    override fun equals(other: Any?): Boolean = other is MiniAppUrl && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    sealed interface Validation {
        data class Valid(val url: MiniAppUrl) : Validation
        data class Invalid(val reason: Reason) : Validation
    }

    enum class Reason { EMPTY, TOO_LONG, NOT_HTTPS, FRAGMENT, BAD_CHARACTER, NO_HOST, NO_PATH }

    companion object {
        const val MAX_LENGTH = 512

        private const val SCHEME = "https://"

        /** RFC 3986 unreserved, gen-delims except `#`, sub-delims, and `%` (Specification §13.6). */
        private const val ALLOWED_PUNCTUATION = "-._~:/?[]@!$&'()*+,;=%"

        /** Checks [input] exactly as given: callers trim typed input first. */
        fun validate(input: String): Validation {
            if (input.isEmpty()) return invalid(Reason.EMPTY)
            if (input.length > MAX_LENGTH) return invalid(Reason.TOO_LONG)
            if (!input.startsWith(SCHEME)) return invalid(Reason.NOT_HTTPS)
            if ('#' in input) return invalid(Reason.FRAGMENT)
            if (!hasOnlyAllowedCharacters(input)) return invalid(Reason.BAD_CHARACTER)

            val rest = input.substring(SCHEME.length)
            val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
            if (hostOf(rest.substring(0, authorityEnd)).isEmpty()) return invalid(Reason.NO_HOST)
            if (authorityEnd == rest.length || rest[authorityEnd] != '/') return invalid(Reason.NO_PATH)
            return Validation.Valid(MiniAppUrl(input))
        }

        private fun invalid(reason: Reason) = Validation.Invalid(reason)

        private fun hasOnlyAllowedCharacters(s: String): Boolean {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in ALLOWED_PUNCTUATION
                if (!ok) return false
                if (c == '%') {
                    if (i + 2 >= s.length || !isHex(s[i + 1]) || !isHex(s[i + 2])) return false
                    i += 2
                }
                i++
            }
            return true
        }

        private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        /** The host of an authority: without `userinfo@` and `:port`; `[v6]` kept whole. */
        private fun hostOf(authority: String): String {
            val hostPort = authority.substringAfterLast('@')
            return if (hostPort.startsWith('[')) {
                val close = hostPort.indexOf(']')
                if (close <= 1) "" else hostPort.substring(0, close + 1)
            } else {
                hostPort.substringBefore(':')
            }
        }
    }
}
