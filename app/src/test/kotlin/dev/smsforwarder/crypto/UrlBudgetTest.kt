package dev.smsforwarder.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Button URL size budget (Specification §12.4). */
class UrlBudgetTest {

    @Test
    fun budgets_matchTheVectors() {
        assertTrue(CryptoVectors.budgets.isNotEmpty())
        for (b in CryptoVectors.budgets) {
            assertEquals("L=${b.maxUrl} url=${b.urlLength}", b.budget, UrlBudget.partBudget(b.urlLength, b.maxUrl))
        }
    }

    @Test
    fun specExample_45CharacterUrl() {
        val url = "https://" + "x".repeat(45 - "https://".length - 1) + "/"
        assertEquals(45, url.length)
        assertEquals(2179, UrlBudget.partBudget(url))
    }

    @Test
    fun maxButtonUrlLength_isTheChosenValueAndFitsTheMarkupBudget() {
        assertEquals(3000, UrlBudget.MAX_BUTTON_URL_LENGTH)
        assertTrue(PayloadV1.MAX_PARTS * UrlBudget.MAX_BUTTON_URL_LENGTH <= UrlBudget.MAX_MARKUP_URL_CHARS)
        assertEquals(9000, UrlBudget.MAX_MARKUP_URL_CHARS)
    }

    @Test
    fun everyPaddedSizeUpToTheBudget_fitsTheButtonUrl() {
        val l = UrlBudget.MAX_BUTTON_URL_LENGTH
        for (urlLength in 13..512) {
            val budget = UrlBudget.partBudget(urlLength)
            assertTrue(budget > 0)
            for (padded in 1..budget) {
                val payloadChars = (4 * (PayloadV1.OVERHEAD + padded) + 2) / 3 // ceil(4n/3), no '=' padding
                if (urlLength + 3 + payloadChars > l) fail("url=$urlLength padded=$padded")
            }
            // The budget is tight: one more byte would overflow.
            val over = (4 * (PayloadV1.OVERHEAD + budget + 1) + 2) / 3
            assertTrue("url=$urlLength budget+1", urlLength + 3 + over > l)
        }
    }
}
