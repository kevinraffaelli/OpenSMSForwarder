package dev.smsforwarder.rules

import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.Sms
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Specification §5. Africa/Johannesburg has no DST, so local times are stable. */
class RuleEngineTest {

    private val zone: ZoneId = ZoneId.of("Africa/Johannesburg")
    private val engine = RuleEngine()
    private val noContacts = ContactNameLookup { null }

    // 2026-11-13 is a Friday (ISO 5); 2026-11-14 a Saturday (ISO 6).
    private fun at(iso: String): Long =
        LocalDateTime.parse(iso).atZone(zone).toInstant().toEpochMilli()

    private fun sms(
        body: String = "hello",
        from: String = "+27825550100",
        time: String = "2026-11-13T12:00:00",
    ) = Sms(from = from, body = body, timestamp = at(time))

    private fun rule(
        vararg predicates: Predicate,
        match: Match = Match.ALL,
        enabled: Boolean = true,
        id: String = "r",
    ) = Rule(id = id, name = id, enabled = enabled, predicates = predicates.toList(), match = match)

    private suspend fun matches(
        sms: Sms,
        vararg rules: Rule,
        contacts: ContactNameLookup = noContacts,
    ): Boolean = engine.evaluate(rules.toList(), sms, contacts, zone)

    private suspend fun predicateMatches(p: Predicate, sms: Sms, contacts: ContactNameLookup = noContacts) =
        matches(sms, rule(p), contacts = contacts)

    // --- Rule combination (§5.2) ---

    @Test
    fun noRules_neverMatch() = runTest {
        assertFalse(matches(sms()))
    }

    @Test
    fun matchAll_needsEveryEnabledPredicate() = runTest {
        val r = rule(Predicate.ContainsKeyword("otp"), Predicate.ContainsKeyword("bank"))
        assertTrue(matches(sms("Your bank OTP"), r))
        assertFalse(matches(sms("Your OTP"), r))
    }

    @Test
    fun matchAny_needsOneEnabledPredicate() = runTest {
        val r = rule(Predicate.ContainsKeyword("otp"), Predicate.ContainsKeyword("bank"), match = Match.ANY)
        assertTrue(matches(sms("Your OTP"), r))
        assertTrue(matches(sms("bank"), r))
        assertFalse(matches(sms("nothing"), r))
    }

    @Test
    fun disabledPredicates_areSkipped() = runTest {
        val all = rule(Predicate.ContainsKeyword("otp"), Predicate.ContainsKeyword("bank", enabled = false))
        assertTrue(matches(sms("otp"), all))

        val any = rule(
            Predicate.ForwardAll(enabled = false),
            Predicate.ContainsKeyword("otp"),
            match = Match.ANY,
        )
        assertFalse(matches(sms("nothing"), any))
    }

    @Test
    fun zeroEnabledPredicates_neverMatch_inBothModes() = runTest {
        for (mode in Match.entries) {
            val r = rule(Predicate.ForwardAll(enabled = false), Predicate.ContainsKeyword("x", enabled = false), match = mode)
            assertFalse("match=$mode", matches(sms("x"), r))
        }
    }

    @Test
    fun disabledRule_isSkipped() = runTest {
        assertFalse(matches(sms(), rule(Predicate.ForwardAll(), enabled = false)))
    }

    @Test
    fun rules_areOrdTogether() = runTest {
        val a = rule(Predicate.ContainsKeyword("alpha"), id = "a")
        val b = rule(Predicate.ContainsKeyword("beta"), id = "b")
        assertTrue(matches(sms("beta"), a, b))
        assertTrue(matches(sms("alpha"), a, b))
        assertFalse(matches(sms("gamma"), a, b))
        assertTrue(matches(sms("x"), rule(Predicate.ForwardAll(), enabled = false, id = "off"), rule(Predicate.ForwardAll(), id = "on")))
    }

    // --- containsKeyword ---

    @Test
    fun keyword_caseInsensitiveSubstring() = runTest {
        assertTrue(predicateMatches(Predicate.ContainsKeyword("OTP"), sms("your otp is 1234")))
        assertFalse(predicateMatches(Predicate.ContainsKeyword("pin"), sms("your otp is 1234")))
    }

    @Test
    fun keyword_emptyOrBlank_neverMatches() = runTest {
        assertFalse(predicateMatches(Predicate.ContainsKeyword(""), sms("anything")))
        assertFalse(predicateMatches(Predicate.ContainsKeyword("  "), sms("a  b")))
    }

    // --- fromNumber ---

    @Test
    fun fromNumber_ignoresFormatting() = runTest {
        assertTrue(predicateMatches(Predicate.FromNumber("+27 (82) 555-0100"), sms(from = "27825550100")))
        assertTrue(predicateMatches(Predicate.FromNumber("27825550100"), sms(from = "+27 82 555 0100")))
        assertFalse(predicateMatches(Predicate.FromNumber("27825550101"), sms(from = "+27825550100")))
    }

    @Test
    fun fromNumber_alphanumericSenderIds() = runTest {
        // Regression: digits-only normalization made every alphanumeric ID equal "".
        assertFalse(predicateMatches(Predicate.FromNumber("MyBank"), sms(from = "MTN")))
        assertTrue(predicateMatches(Predicate.FromNumber("MyBank"), sms(from = "mybank")))
    }

    @Test
    fun fromNumber_nationalAndInternationalFormsDiffer() = runTest {
        assertFalse(predicateMatches(Predicate.FromNumber("0825550100"), sms(from = "+27825550100")))
    }

    @Test
    fun fromNumber_emptyNormalizedValue_neverMatches() = runTest {
        assertFalse(predicateMatches(Predicate.FromNumber(""), sms(from = "")))
        assertFalse(predicateMatches(Predicate.FromNumber(" +-() "), sms(from = "")))
        assertFalse(predicateMatches(Predicate.FromNumber("+"), sms(from = "+")))
    }

    // --- regex ---

    @Test
    fun regex_findsAnywhereInBody() = runTest {
        assertTrue(predicateMatches(Predicate.Regex("\\b\\d{6}\\b"), sms("code 123456 ok")))
        assertFalse(predicateMatches(Predicate.Regex("^\\d{6}$"), sms("code 123456 ok")))
    }

    @Test
    fun regex_blankOrInvalid_isFalseAndDoesNotThrow() = runTest {
        assertFalse(predicateMatches(Predicate.Regex(""), sms("x")))
        assertFalse(predicateMatches(Predicate.Regex("   "), sms("a   b")))
        assertFalse(predicateMatches(Predicate.Regex("([unclosed"), sms("([unclosed")))
        // An invalid regex in an `any` rule doesn't stop the other predicate.
        val r = rule(Predicate.Regex("*"), Predicate.ContainsKeyword("ok"), match = Match.ANY)
        assertTrue(matches(sms("ok"), r))
    }

    // --- senderName ---

    @Test
    fun senderName_trimmedCaseInsensitive() = runTest {
        val contacts = ContactNameLookup { from -> if (from == "+27825550100") "  Alice Smith " else null }
        assertTrue(predicateMatches(Predicate.SenderName("alice smith"), sms(), contacts))
        assertFalse(predicateMatches(Predicate.SenderName("Bob"), sms(), contacts))
    }

    @Test
    fun senderName_unknownOrUnavailableContact_isFalse() = runTest {
        assertFalse(predicateMatches(Predicate.SenderName("Alice"), sms(), noContacts))
    }

    // --- Messages read from notifications (§5.3, §14.3) ---

    @Test
    fun senderName_onANotification_isTheShownSender_withoutContacts() = runTest {
        // A lookup that would name everybody "Mallory" must not be asked.
        val contacts = ContactNameLookup { "Mallory" }
        for (source in listOf(Sms.Source.MESSAGES, Sms.Source.WHATSAPP)) {
            val shown = sms(from = " Alice Smith ").copy(source = source)
            assertTrue(predicateMatches(Predicate.SenderName("alice smith"), shown, contacts))
            assertFalse(predicateMatches(Predicate.SenderName("Mallory"), shown, contacts))
            assertFalse(predicateMatches(Predicate.SenderName("Alice"), shown, contacts))
            // No sender shown: never a match, not even for a blank name.
            assertFalse(predicateMatches(Predicate.SenderName(" "), sms(from = "").copy(source = source), contacts))
        }
    }

    @Test
    fun fromNumber_onANotification_matchesAShownNumberOrSenderId() = runTest {
        for (source in listOf(Sms.Source.MESSAGES, Sms.Source.WHATSAPP)) {
            // An unknown sender is shown as its number, a business as its name.
            assertTrue(predicateMatches(Predicate.FromNumber("082 555 0104"), sms(from = "0825550104").copy(source = source)))
            assertTrue(predicateMatches(Predicate.FromNumber("mybank"), sms(from = "MyBank").copy(source = source)))
            // A saved contact is shown by name, so its number doesn't match.
            assertFalse(predicateMatches(Predicate.FromNumber("0825550104"), sms(from = "Alice Smith").copy(source = source)))
        }
    }

    @Test
    fun bodyRules_applyToEverySource() = runTest {
        for (source in Sms.Source.entries) {
            val message = sms(body = "Your OTP is 482913").copy(source = source)
            assertTrue(predicateMatches(Predicate.Regex("(?i)\\botp\\b"), message))
            assertTrue(predicateMatches(Predicate.ContainsKeyword("otp"), message))
            assertTrue(predicateMatches(Predicate.ForwardAll(), message))
        }
    }

    // --- timeWindow (minutes since midnight; ISO days) ---

    private fun window(start: String, end: String, vararg days: Int) = Predicate.TimeWindow(
        startMinutes = minutes(start),
        endMinutes = minutes(end),
        days = days.toSet(),
    )

    private fun minutes(hhmm: String): Int = hhmm.substringBefore(':').toInt() * 60 + hhmm.substringAfter(':').toInt()

    @Test
    fun timeWindow_inclusiveToTheMinute() = runTest {
        val w = window("08:00", "17:00", 5)
        assertTrue(predicateMatches(w, sms(time = "2026-11-13T08:00:00")))
        assertTrue(predicateMatches(w, sms(time = "2026-11-13T17:00:59")))
        assertFalse(predicateMatches(w, sms(time = "2026-11-13T17:01:00")))
        assertFalse(predicateMatches(w, sms(time = "2026-11-13T07:59:59")))
        assertFalse("wrong day", predicateMatches(w, sms(time = "2026-11-14T12:00:00")))
    }

    @Test
    fun timeWindow_startEqualsEnd_isOneMinute() = runTest {
        val w = window("12:30", "12:30", 5)
        assertTrue(predicateMatches(w, sms(time = "2026-11-13T12:30:00")))
        assertTrue(predicateMatches(w, sms(time = "2026-11-13T12:30:59")))
        assertFalse(predicateMatches(w, sms(time = "2026-11-13T12:31:00")))
        assertFalse(predicateMatches(w, sms(time = "2026-11-13T12:29:59")))
    }

    @Test
    fun timeWindow_acrossMidnight_belongsToStartDay() = runTest {
        val w = window("22:00", "02:00", 5) // Friday night
        assertTrue(predicateMatches(w, sms(time = "2026-11-13T22:00:00")))
        assertTrue(predicateMatches(w, sms(time = "2026-11-13T23:59:59")))
        assertTrue("Sat 01:00", predicateMatches(w, sms(time = "2026-11-14T01:00:00")))
        assertTrue(predicateMatches(w, sms(time = "2026-11-14T02:00:59")))
        assertFalse(predicateMatches(w, sms(time = "2026-11-14T02:01:00")))
        assertFalse("Fri 01:00", predicateMatches(w, sms(time = "2026-11-13T01:00:00")))
        assertFalse("Sat 22:00", predicateMatches(w, sms(time = "2026-11-14T22:00:00")))
    }

    @Test
    fun timeWindow_acrossMidnight_sundayWrapsToMonday() = runTest {
        val w = window("23:00", "01:00", 7)
        assertTrue(predicateMatches(w, sms(time = "2026-11-16T00:30:00"))) // Monday
        assertFalse(predicateMatches(w, sms(time = "2026-11-15T00:30:00"))) // Sunday
    }

    @Test
    fun timeWindow_usesGivenZone() = runTest {
        val w = window("08:00", "17:00", 5)
        // 10:00 in Johannesburg (UTC+2) is 08:00 UTC; outside the window in Tokyo (17:00 local).
        val s = sms(time = "2026-11-13T10:00:00")
        assertTrue(engine.evaluate(listOf(rule(w)), s, noContacts, zone))
        assertFalse(engine.evaluate(listOf(rule(window("08:00", "09:00", 5))), s, noContacts, ZoneId.of("Asia/Tokyo")))
    }

    @Test
    fun timeWindow_emptyOrInvalidDays_neverMatch() = runTest {
        val s = sms(time = "2026-11-13T12:00:00")
        assertFalse(predicateMatches(window("00:00", "23:59"), s))
        assertFalse(predicateMatches(window("00:00", "23:59", 0, 8, -1), s))
        // Invalid days are ignored, valid ones still apply.
        assertTrue(predicateMatches(window("00:00", "23:59", 0, 5, 9), s))
    }

    @Test
    fun timeWindow_minutesOutOfRange_neverMatch() = runTest {
        val s = sms(time = "2026-11-13T12:00:00")
        val all = setOf(1, 2, 3, 4, 5, 6, 7)
        assertFalse(predicateMatches(Predicate.TimeWindow(-1, 1000, all), s))
        assertFalse(predicateMatches(Predicate.TimeWindow(0, 1440, all), s))
        assertTrue(predicateMatches(Predicate.TimeWindow(0, 1439, all), s))
    }

    // --- forwardAll ---

    @Test
    fun forwardAll_alwaysMatches() = runTest {
        assertTrue(predicateMatches(Predicate.ForwardAll(), sms(body = "", from = "")))
    }
}
