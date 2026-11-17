package dev.smsforwarder.telegram

import dev.smsforwarder.telegram.MiniAppUrl.Reason
import dev.smsforwarder.telegram.MiniAppUrl.Validation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Specification §13.6 and the Mini App URL defaults of docs/DECISIONS.md. */
class MiniAppUrlTest {

    private fun reasonOf(input: String): Reason? = (MiniAppUrl.validate(input) as? Validation.Invalid)?.reason

    private fun assertValid(input: String) {
        val v = MiniAppUrl.validate(input)
        assertTrue("expected valid: $input, got $v", v is Validation.Valid)
        assertEquals(input, (v as Validation.Valid).url.value)
    }

    /** `https://` + host + `/` + path padding to exactly [length] characters. */
    private fun urlOfLength(length: Int): String {
        val prefix = "https://example.com/"
        return prefix + "a".repeat(length - prefix.length)
    }

    @Test
    fun validExamples_ofLength13_45_512() {
        assertEquals(13, "https://a.b/c".length)
        assertValid("https://a.b/c")
        assertValid(urlOfLength(45).also { assertEquals(45, it.length) })
        assertValid(urlOfLength(512).also { assertEquals(512, it.length) })
    }

    @Test
    fun validExamples_withPortUserinfoIpv6QueryAndPercent() {
        assertValid("https://host/")
        assertValid("https://host:8443/app/")
        assertValid("https://u@host/x")
        assertValid("https://[2001:db8::1]/m")
        assertValid("https://owner.github.io/sms/?v=1&x=a%2Fb")
        assertValid("https://h/-._~:/?[]@!$&'()*+,;=%41")
    }

    @Test
    fun scheme_mustBeLowercaseHttps() {
        assertEquals(Reason.NOT_HTTPS, reasonOf("http://example.com/"))
        assertEquals(Reason.NOT_HTTPS, reasonOf("HTTPS://example.com/"))
        assertEquals(Reason.NOT_HTTPS, reasonOf("example.com/"))
        assertEquals(Reason.NOT_HTTPS, reasonOf(" https://example.com/"))
    }

    @Test
    fun empty_andTooLong() {
        assertEquals(Reason.EMPTY, reasonOf(""))
        assertEquals(Reason.TOO_LONG, reasonOf(urlOfLength(513)))
    }

    @Test
    fun fragment_isRejected() {
        assertEquals(Reason.FRAGMENT, reasonOf("https://example.com/#"))
        assertEquals(Reason.FRAGMENT, reasonOf("https://example.com/app#m=x"))
    }

    @Test
    fun charactersThatCouldBePercentEncoded_areRejected() {
        for (bad in listOf(" ", "|", "\"", "<", ">", "\\", "^", "`", "{", "}", "é", "中", " ", "\n", "\t")) {
            assertEquals("char ${bad.codePointAt(0)}", Reason.BAD_CHARACTER, reasonOf("https://example.com/a${bad}b"))
        }
        assertEquals(Reason.BAD_CHARACTER, reasonOf("https://example.com/ "))
    }

    @Test
    fun percent_mustBeFollowedByTwoHexDigits() {
        assertEquals(Reason.BAD_CHARACTER, reasonOf("https://example.com/%"))
        assertEquals(Reason.BAD_CHARACTER, reasonOf("https://example.com/%4"))
        assertEquals(Reason.BAD_CHARACTER, reasonOf("https://example.com/%zz"))
        assertEquals(Reason.BAD_CHARACTER, reasonOf("https://example.com/%4g"))
    }

    @Test
    fun host_mustBeNonEmpty() {
        assertEquals(Reason.NO_HOST, reasonOf("https:///path"))
        assertEquals(Reason.NO_HOST, reasonOf("https://:443/path"))
        assertEquals(Reason.NO_HOST, reasonOf("https://user@/path"))
        assertEquals(Reason.NO_HOST, reasonOf("https://[]/path"))
        assertEquals(Reason.NO_HOST, reasonOf("https://"))
    }

    @Test
    fun path_isRequired() {
        assertEquals(Reason.NO_PATH, reasonOf("https://example.com"))
        assertEquals(Reason.NO_PATH, reasonOf("https://example.com:8443"))
        assertEquals(Reason.NO_PATH, reasonOf("https://example.com?x=1"))
    }

    @Test
    fun equality_andToString_useTheValue() {
        val a = (MiniAppUrl.validate("https://a.b/c") as Validation.Valid).url
        val b = (MiniAppUrl.validate("https://a.b/c") as Validation.Valid).url
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals("https://a.b/c", a.toString())
    }
}
