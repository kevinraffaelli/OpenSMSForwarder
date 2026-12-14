package dev.smsforwarder.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Specification §14.4: an SMS and the notification about it are forwarded once. */
class RecentMessagesTest {

    private var clock = 1_000_000L
    private val recent = RecentMessages { clock }

    @Test
    fun aNotedSms_isTakenOnce() {
        recent.noteSms("Your code is 123456")

        assertTrue(recent.takeSms("Your code is 123456"))
        assertFalse(recent.takeSms("Your code is 123456"))
    }

    @Test
    fun twoEqualSms_takeTwoNotifications() {
        recent.noteSms("ok")
        recent.noteSms("ok")

        assertTrue(recent.takeSms("ok"))
        assertTrue(recent.takeSms("ok"))
        assertFalse(recent.takeSms("ok"))
    }

    @Test
    fun anotherText_isNotTaken() {
        recent.noteSms("Your code is 123456")

        assertFalse(recent.takeSms("Your code is 654321"))
        assertTrue(recent.takeSms("Your code is 123456"))
    }

    @Test
    fun aNotedSms_expiresAfterItsWindow() {
        recent.noteSms("hello")
        clock += RecentMessages.SMS_WINDOW_MS
        assertTrue(recent.takeSms("hello"))

        recent.noteSms("hello")
        clock += RecentMessages.SMS_WINDOW_MS + 1
        assertFalse(recent.takeSms("hello"))
    }

    @Test
    fun aClaim_isTakenOnce_andOutlivesAndroidsThreeHours() {
        recent.claim("445566 is your code")
        clock += 3 * 60 * 60 * 1000L + 60_000L

        assertTrue(recent.takeClaim("445566 is your code"))
        assertFalse(recent.takeClaim("445566 is your code"))
    }

    @Test
    fun aClaim_expiresAfterItsWindow() {
        recent.claim("hello")
        clock += RecentMessages.CLAIM_WINDOW_MS + 1

        assertFalse(recent.takeClaim("hello"))
    }

    @Test
    fun smsMarksAndClaims_areSeparate() {
        recent.noteSms("hello")
        assertFalse(recent.takeClaim("hello"))

        recent.claim("world")
        assertFalse(recent.takeSms("world"))
    }

    @Test
    fun lineBreaksAndSpacing_doNotMatter() {
        recent.noteSms("445566 is your Example code.\n\n@example.com #445566")

        assertTrue(recent.takeSms("  445566 is your Example code. @example.com   #445566 "))
    }

    @Test
    fun aNotificationCutAfterTheFingerprint_stillMatches() {
        val long = "Start of a long message. " + "x".repeat(2000)
        recent.noteSms(long)

        // Android caps a notification's text at 1,024 characters.
        assertTrue(recent.takeSms(long.take(1024)))
    }

    @Test
    fun theFingerprint_countsCodePoints_andHoldsNoText() {
        val emoji = "😀".repeat(RecentMessages.FINGERPRINT_CODE_POINTS)
        assertEquals(RecentMessages.fingerprint(emoji), RecentMessages.fingerprint(emoji + "tail"))
        assertNotEquals(RecentMessages.fingerprint(emoji), RecentMessages.fingerprint(emoji.dropLast(2)))

        val fingerprint = RecentMessages.fingerprint("Your code is 123456")
        assertTrue(fingerprint.matches(Regex("[0-9a-f]{64}")))
        assertFalse(fingerprint.contains("123456"))
    }

    @Test
    fun onlyTheNewestMarks_areKept() {
        recent.noteSms("first")
        repeat(RecentMessages.MAX_MARKS) { recent.noteSms("filler $it") }

        assertFalse(recent.takeSms("first"))
        assertTrue(recent.takeSms("filler 0"))
    }
}
