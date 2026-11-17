package dev.smsforwarder.ui

import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.rules.RuleDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule list's and editor's wording (Specification §5). */
class RuleTextTest {

    private fun rule(vararg p: Predicate, enabled: Boolean = true) =
        Rule(id = "r", name = "R", enabled = enabled, predicates = p.toList())

    @Test
    fun formatMinutes() {
        assertEquals("00:00", RuleText.formatMinutes(0))
        assertEquals("09:05", RuleText.formatMinutes(9 * 60 + 5))
        assertEquals("23:59", RuleText.formatMinutes(1439))
    }

    @Test
    fun formatDays() {
        assertEquals("Every day", RuleText.formatDays((1..7).toSet()))
        assertEquals("Mon–Fri", RuleText.formatDays((1..5).toSet()))
        assertEquals("Sat, Sun", RuleText.formatDays(setOf(7, 6)))
        assertEquals("Mon, Wed, Fri–Sun", RuleText.formatDays(setOf(1, 3, 5, 6, 7)))
        assertEquals("Thu", RuleText.formatDays(setOf(4, 9)))
        assertEquals("No days", RuleText.formatDays(setOf(0)))
    }

    @Test
    fun summary_listsOnlyEnabledConditions() {
        val r = rule(
            Predicate.ContainsKeyword("OTP"),
            Predicate.FromNumber("+27 82 555 0100", enabled = false),
            Predicate.Regex("\\d{6}"),
            Predicate.SenderName("Alice"),
            Predicate.TimeWindow(1320, 120, setOf(5, 6)),
            Predicate.ForwardAll(),
        )
        assertEquals(
            "Keyword \"OTP\" · Regex \\d{6} · Sender Alice · Fri, Sat 22:00–02:00 (next day) · Every SMS",
            RuleText.summary(r),
        )
        assertEquals("From MyBank", RuleText.describe(Predicate.FromNumber("MyBank")))
        assertEquals("Mon–Fri 09:00–17:00", RuleText.describe(Predicate.TimeWindow(540, 1020, (1..5).toSet())))
        assertEquals("No conditions on", RuleText.summary(rule(Predicate.ForwardAll(enabled = false))))
    }

    @Test
    fun badges() {
        assertEquals(emptyList<RuleBadge>(), RuleText.badges(rule(Predicate.ForwardAll())))
        assertEquals(
            listOf(RuleBadge.INVALID_REGEX, RuleBadge.NEVER_MATCHES),
            RuleText.badges(rule(Predicate.Regex("(", enabled = false))),
        )
        // A disabled rule never "never matches"; a disabled senderName needs no contacts.
        assertEquals(
            listOf(RuleBadge.INVALID_REGEX),
            RuleText.badges(rule(Predicate.Regex("(", enabled = false), Predicate.SenderName("A", enabled = false), enabled = false)),
        )
        assertEquals(listOf(RuleBadge.NEEDS_CONTACTS), RuleText.badges(rule(Predicate.SenderName("Alice"))))
    }

    @Test
    fun newPredicates_ofEveryType_haveTheirType() {
        for (type in PredicateType.entries) {
            val p = RuleText.newPredicate(type)
            assertEquals(type, RuleText.typeOf(p))
            assertTrue(p.enabled)
        }
        // A new time window is valid as it is; the text ones need input.
        assertEquals(null, RuleDraft.predicateIssue(RuleText.newPredicate(PredicateType.TIME_WINDOW)))
        assertEquals(null, RuleDraft.predicateIssue(RuleText.newPredicate(PredicateType.FORWARD_ALL)))
    }

    @Test
    fun errorAndWarningTexts() {
        assertEquals(
            "Condition 2: Choose at least one day.",
            RuleText.errorText(RuleDraft.DraftError.InPredicate(1, RuleDraft.PredicateIssue.NoDays)),
        )
        assertEquals("2 invalid regexes are saved turned off.", RuleText.warningText(RuleDraft.DraftWarning.InvalidRegexDisabled(2)))
        assertEquals("Match any", "Match ${RuleText.matchLabel(Match.ANY).lowercase()}")
    }
}
