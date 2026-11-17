package dev.smsforwarder.crypto

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plaintext parts and splitting (Specification §12.3–§12.4). */
class PartSplitterTest {

    private val header = "SMS from 123\n2026-11-15T10:14:00\n"
    private val headerBytes = header.toByteArray(Charsets.UTF_8).size

    /** A budget whose share capacity is exactly [cap] bytes. */
    private fun budgetFor(cap: Int, head: String = header) = cap + 1 + head.toByteArray(Charsets.UTF_8).size

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    @Test
    fun shortBody_givesOnePart() {
        val parts = PartSplitter.split(header, "hello", budgetFor(100))
        assertEquals(listOf(header + "hello"), parts)
    }

    @Test
    fun emptyBody_givesTheHeaderAlone() {
        assertEquals(listOf(header), PartSplitter.split(header, "", budgetFor(10)))
    }

    @Test
    fun bodyThatFitsExactly_givesOnePart() {
        val budget = budgetFor(10)
        val parts = PartSplitter.split(header, "a".repeat(10), budget)
        assertEquals(1, parts.size)
        assertEquals(budget - 1, bytes(parts[0]))
    }

    @Test
    fun longerBody_givesTwoParts() {
        val body = "a".repeat(10) + "b".repeat(5)
        val parts = PartSplitter.split(header, body, budgetFor(10))
        assertEquals(listOf(header + "a".repeat(10), header + "b".repeat(5)), parts)
    }

    @Test
    fun bodyFillingThreeParts_isNotTruncated() {
        val body = "a".repeat(10) + "b".repeat(10) + "c".repeat(10)
        val parts = PartSplitter.split(header, body, budgetFor(10))
        assertEquals(listOf(header + "a".repeat(10), header + "b".repeat(10), header + "c".repeat(10)), parts)
    }

    @Test
    fun overflowingBody_cutsPartThreeWithEllipsis() {
        val budget = budgetFor(10)
        val body = "a".repeat(10) + "b".repeat(10) + "c".repeat(11)
        val parts = PartSplitter.split(header, body, budget)
        assertEquals(3, parts.size)
        assertEquals(header + "c".repeat(7) + "…", parts[2])
        assertEquals(budget - 1, bytes(parts[2]))
        for (p in parts) {
            assertTrue(p.startsWith(header))
            assertTrue(bytes(p) <= budget - 1)
        }
    }

    @Test
    fun aCharacterThatWouldCrossTheCap_movesWholeToTheNextPart() {
        // cap 10: 9 ASCII bytes, then a 2-, 3- or 4-byte character that doesn't fit.
        for ((ch, size) in listOf("é" to 2, "中" to 3, "😀" to 4)) {
            val parts = PartSplitter.split(header, "a".repeat(9) + ch + "z", budgetFor(10))
            assertEquals(ch, listOf(header + "a".repeat(9), header + ch + "z"), parts)
            assertEquals(ch, headerBytes + 9, bytes(parts[0]))
            assertEquals(ch, headerBytes + size + 1, bytes(parts[1]))
        }
        // When it fits exactly, it stays.
        for ((ch, size) in listOf("é" to 2, "中" to 3, "😀" to 4)) {
            val parts = PartSplitter.split(header, "a".repeat(10 - size) + ch + "z", budgetFor(10))
            assertEquals(ch, header + "a".repeat(10 - size) + ch, parts[0])
            assertEquals(ch, header + "z", parts[1])
        }
    }

    @Test
    fun truncationNeverSplitsAFourByteCharacter() {
        // cap 10, ellipsis leaves 7 bytes in part 3: 4 + an emoji (4) doesn't fit.
        val body = "a".repeat(10) + "b".repeat(10) + "cccc😀" + "d".repeat(10)
        val parts = PartSplitter.split(header, body, budgetFor(10))
        assertEquals(header + "cccc…", parts[2])
    }

    @Test
    fun unpairedSurrogates_becomeReplacementCharacters() {
        val body = "a\uD83Db\uDE00c😀\uD83D"
        val parts = PartSplitter.split("H\uDE00\n", body, budgetFor(100, "H�\n"))
        assertEquals(listOf("H�\na�b�c😀�"), parts)
        assertEquals(bytes(parts[0]), PartSplitter.utf8Size(parts[0]))
    }

    @Test
    fun sanitize_leavesValidTextUnchanged() {
        val s = "a é 中 😀 👨‍👩‍👧"
        assertTrue(s === PartSplitter.sanitize(s))
    }

    @Test
    fun headerLeavingTooLittleRoom_isRejected() {
        assertThrows(IllegalArgumentException::class.java) { PartSplitter.split(header, "x", budgetFor(3)) }
        PartSplitter.split(header, "x", budgetFor(4)) // the smallest allowed
    }

    private val fragments = listOf(
        "a", "Z", " ", "0", "é", "ß", "中", "文", "😀", "👨‍👩‍👧", "é", "\r\n", "\n",
        "\uD83D", "\uDE00", "—", "✓",
    )

    private fun randomText(rnd: Random, maxFragments: Int) = buildString {
        repeat(rnd.nextInt(maxFragments + 1)) { append(fragments[rnd.nextInt(fragments.size)]) }
    }

    private fun strictUtf8RoundTrip(s: String): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(s.toByteArray(Charsets.UTF_8))).toString()
    }

    private fun hasUnpairedSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) {
                i += 2
            } else {
                if (Character.isSurrogate(c)) return true
                i++
            }
        }
        return false
    }

    @Test
    fun property_partsFitAreValidAndRejoin() {
        val rnd = Random(0x5EED_0006L)
        var truncatedCases = 0
        var multiPartCases = 0
        repeat(5_000) { case ->
            val head = randomText(rnd, 6) + "\n"
            val cleanHead = PartSplitter.sanitize(head)
            val budget = bytes(cleanHead) + 1 + 4 + rnd.nextInt(300)
            val body = randomText(rnd, 400)
            val cleanBody = PartSplitter.sanitize(body)
            val cap = budget - 1 - bytes(cleanHead)

            val parts = PartSplitter.split(head, body, budget)
            val msg = "case $case"

            assertTrue(msg, parts.size in 1..PayloadV1.MAX_PARTS)
            val shares = parts.map {
                assertTrue(msg, it.startsWith(cleanHead))
                assertTrue(msg, bytes(it) <= budget - 1)
                assertEquals(msg, it, strictUtf8RoundTrip(it))
                assertFalse(msg, hasUnpairedSurrogate(it))
                it.substring(cleanHead.length)
            }
            // Every non-final share is greedy-full: the next code point wouldn't fit.
            var offset = 0
            for (share in shares.dropLast(1)) {
                offset += share.length
                val next = String(Character.toChars(cleanBody.codePointAt(offset)))
                assertTrue(msg, bytes(share) + bytes(next) > cap)
            }

            val truncated = shares.size == PayloadV1.MAX_PARTS && shares.joinToString("") != cleanBody
            if (truncated) {
                truncatedCases++
                assertTrue(msg, shares.last().endsWith(PartSplitter.ELLIPSIS))
                val joined = shares.joinToString("").removeSuffix(PartSplitter.ELLIPSIS)
                assertTrue(msg, cleanBody.startsWith(joined))
                assertTrue(msg, joined.length < cleanBody.length)
                assertFalse(msg, joined.isNotEmpty() && Character.isHighSurrogate(joined.last()))
            } else {
                assertEquals(msg, cleanBody, shares.joinToString(""))
            }
            if (parts.size > 1) multiPartCases++
        }
        // The generator really exercises splitting and truncation.
        assertTrue(truncatedCases > 500)
        assertTrue(multiPartCases > 1_000)
    }
}
