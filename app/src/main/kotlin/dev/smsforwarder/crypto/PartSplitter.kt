package dev.smsforwarder.crypto

/**
 * Splits one message's plaintext into at most [PayloadV1.MAX_PARTS] parts
 * that each fit a part budget (Specification §12.3–§12.4).
 *
 * Every part is `header + share`: the header lines repeat in each part, and
 * the body is cut only at code-point boundaries, filling each part greedily.
 * A body that doesn't fit in three parts has part 3 cut and ending with "…",
 * counted inside its budget. All sizes are UTF-8 bytes, never `String.length`.
 */
object PartSplitter {

    /** Appended to a truncated part 3 (Specification §12.4); 3 UTF-8 bytes. */
    const val ELLIPSIS = "…"
    private const val ELLIPSIS_BYTES = 3

    /** The longest UTF-8 encoding of one code point. */
    private const val MAX_CODE_POINT_BYTES = 4

    /**
     * Returns 1 to [PayloadV1.MAX_PARTS] parts, each at most `budget − 1`
     * UTF-8 bytes, leaving room for the `0x80` padding marker
     * (Specification §12.2). [budget] is [UrlBudget.partBudget]. Unpaired
     * surrogates in [header] and [body] become U+FFFD first. An empty body
     * gives one part, the header alone.
     */
    fun split(header: String, body: String, budget: Int): List<String> {
        val head = sanitize(header)
        val text = sanitize(body)
        val cap = budget - 1 - utf8Size(head)
        // Room for "…" and any one code point, so every share holds at least
        // one code point. A header this long is a programming error.
        require(cap >= MAX_CODE_POINT_BYTES) { "header leaves no room in the part budget" }

        val shares = ArrayList<String>(PayloadV1.MAX_PARTS)
        var shareStart = 0
        var end = 0
        do {
            shareStart = end
            end = fill(text, shareStart, cap)
            shares += text.substring(shareStart, end)
        } while (end < text.length && shares.size < PayloadV1.MAX_PARTS)

        if (end < text.length) {
            // Still doesn't fit: cut part 3 and end it with "…" (Specification §12.4).
            val cut = fill(text, shareStart, cap - ELLIPSIS_BYTES)
            shares[shares.lastIndex] = text.substring(shareStart, cut) + ELLIPSIS
        }
        return shares.map { head + it }
    }

    /** Replaces every unpaired surrogate with U+FFFD, so UTF-8 byte counts are exact. */
    fun sanitize(s: String): String {
        var i = 0
        var out: StringBuilder? = null
        while (i < s.length) {
            val c = s[i]
            val pairLength = when {
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> 2
                Character.isSurrogate(c) -> 0
                else -> 1
            }
            if (pairLength == 0) {
                if (out == null) out = StringBuilder(s.length).append(s, 0, i)
                out.append('�')
                i++
            } else {
                out?.append(s, i, i + pairLength)
                i += pairLength
            }
        }
        return out?.toString() ?: s
    }

    /** UTF-8 size of [s], which must contain no unpaired surrogates. */
    fun utf8Size(s: String): Int {
        var size = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            size += codePointBytes(cp)
            i += Character.charCount(cp)
        }
        return size
    }

    private fun codePointBytes(cp: Int): Int = when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }

    /** The end index of the longest code-point prefix of `text[start..]` that fits in [cap] bytes. */
    private fun fill(text: String, start: Int, cap: Int): Int {
        var used = 0
        var i = start
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = codePointBytes(cp)
            if (used + n > cap) break
            used += n
            i += Character.charCount(cp)
        }
        return i
    }
}
