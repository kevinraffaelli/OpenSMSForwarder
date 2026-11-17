package dev.smsforwarder.rules

import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.decodeRules
import dev.smsforwarder.domain.encodeRules
import dev.smsforwarder.rules.RuleDraft.DraftError
import dev.smsforwarder.rules.RuleDraft.DraftWarning
import dev.smsforwarder.rules.RuleDraft.PredicateIssue
import dev.smsforwarder.rules.RuleDraft.SaveResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The rule editor's draft: validation, saving and round trips (Specification §5.1–§5.3, D3, D4). */
class RuleDraftTest {

    private val newId = { "new-id" }

    private fun draft(vararg predicates: Predicate, name: String = "R", enabled: Boolean = true) =
        RuleDraft(name = name, enabled = enabled, predicates = predicates.toList())

    private fun saved(d: RuleDraft): Rule = when (val r = d.toRule(newId)) {
        is SaveResult.Saved -> r.rule
        is SaveResult.Invalid -> fail("expected Saved, got ${r.errors}") as Nothing
    }

    private fun errors(d: RuleDraft): List<DraftError> = when (val r = d.toRule(newId)) {
        is SaveResult.Saved -> fail("expected Invalid, got ${r.rule}") as Nothing
        is SaveResult.Invalid -> r.errors
    }

    /** RuleJsonTest's model, which exercises all six types. */
    private val bank = Rule(
        id = "r1",
        name = "Bank",
        enabled = true,
        predicates = listOf(
            Predicate.ContainsKeyword("OTP"),
            Predicate.FromNumber("+27 82 555 0100", enabled = false),
            Predicate.Regex("\\d{6}"),
            Predicate.SenderName("Alice"),
            Predicate.TimeWindow(startMinutes = 1320, endMinutes = 120, days = setOf(5, 6)),
            Predicate.ForwardAll(),
        ),
        match = Match.ALL,
    )

    @Test
    fun blankName_isAnError_andTheNameIsTrimmed() {
        assertEquals(listOf(DraftError.NameBlank), errors(draft(Predicate.ForwardAll(), name = "  ")))
        assertEquals("Bank", saved(draft(Predicate.ForwardAll(), name = "  Bank ")).name)
    }

    @Test
    fun zeroPredicates_isNeverSaved() {
        val e = errors(RuleDraft(name = "Empty"))
        assertEquals(listOf(DraftError.NoPredicates), e)
        // An empty new draft reports both, and still builds no Rule.
        assertEquals(listOf(DraftError.NameBlank, DraftError.NoPredicates), errors(RuleDraft()))
        // No warning either: "never matches" is about a rule that has conditions.
        assertTrue(RuleDraft(name = "Empty").check().warnings.isEmpty())
    }

    @Test
    fun blankKeyword_senderAndPattern_areErrors() {
        assertEquals(
            listOf(
                DraftError.InPredicate(0, PredicateIssue.KeywordBlank),
                DraftError.InPredicate(1, PredicateIssue.SenderBlank),
                DraftError.InPredicate(2, PredicateIssue.PatternBlank),
            ),
            errors(draft(Predicate.ContainsKeyword(" "), Predicate.SenderName(""), Predicate.Regex("\t"))),
        )
    }

    @Test
    fun fromNumber_mustBeNonEmptyAfterNormalization() {
        assertEquals(
            listOf(DraftError.InPredicate(0, PredicateIssue.NumberEmpty)),
            errors(draft(Predicate.FromNumber("+ (-) "))),
        )
        assertEquals("MyBank", (saved(draft(Predicate.FromNumber("MyBank"))).predicates[0] as Predicate.FromNumber).number)
        // Kept as typed: the engine normalizes at match time.
        assertEquals("+27 82 555", (saved(draft(Predicate.FromNumber("+27 82 555"))).predicates[0] as Predicate.FromNumber).number)
    }

    @Test
    fun invalidRegex_isSavedDisabled_withAWarning() {
        val d = draft(Predicate.Regex("("), Predicate.ContainsKeyword("OTP"))
        val check = d.check()
        assertTrue(check.errors.isEmpty())
        assertEquals(listOf<DraftWarning>(DraftWarning.InvalidRegexDisabled(1)), check.warnings)

        val rule = saved(d)
        assertEquals(Predicate.Regex("(", enabled = false), rule.predicates[0])
        assertEquals(Predicate.ContainsKeyword("OTP"), rule.predicates[1])
        assertTrue(RuleDraft.isInvalidRegex(rule.predicates[0]))
        assertFalse(RuleDraft.isInvalidRegex(rule.predicates[1]))
    }

    @Test
    fun invalidRegexAlone_savesARuleThatNeverMatches() {
        val d = draft(Predicate.Regex("[a-"))
        assertEquals(
            listOf(DraftWarning.InvalidRegexDisabled(1), DraftWarning.NeverMatches),
            d.check().warnings,
        )
        val rule = saved(d)
        assertFalse(rule.predicates.single().enabled)
    }

    @Test
    fun regexError_describesThePosition_andValidPatternsHaveNone() {
        val message = RuleDraft.regexError("abc(")
        assertNotNull(message)
        assertTrue(message!!, message.contains("position"))
        assertNull(RuleDraft.regexError("\\d{6}"))
        assertTrue(RuleDraft.predicateIssue(Predicate.Regex("abc(")) is PredicateIssue.PatternInvalid)
        assertFalse(RuleDraft.isInvalidRegex(Predicate.Regex(" "))) // blank is an error, not an invalid regex
    }

    @Test
    fun allConditionsOff_isAWarningNotAnError() {
        val d = draft(Predicate.ContainsKeyword("OTP", enabled = false), Predicate.ForwardAll(enabled = false))
        assertEquals(listOf<DraftWarning>(DraftWarning.NeverMatches), d.check().warnings)
        assertEquals(2, saved(d).predicates.size)
        // A rule that is itself off doesn't warn.
        assertTrue(d.copy(enabled = false).check().warnings.isEmpty())
    }

    @Test
    fun timeWindow_rangeAndDays() {
        assertEquals(
            listOf(
                DraftError.InPredicate(0, PredicateIssue.TimeOutOfRange),
                DraftError.InPredicate(1, PredicateIssue.TimeOutOfRange),
                DraftError.InPredicate(2, PredicateIssue.NoDays),
                DraftError.InPredicate(3, PredicateIssue.NoDays),
            ),
            errors(
                draft(
                    Predicate.TimeWindow(-1, 60, setOf(1)),
                    Predicate.TimeWindow(0, 1440, setOf(1)),
                    Predicate.TimeWindow(0, 60, emptySet()),
                    Predicate.TimeWindow(0, 60, setOf(0, 8)),
                )
            ),
        )
        // Wrapping midnight and a one-minute window are fine (§5.3).
        saved(draft(Predicate.TimeWindow(1320, 120, setOf(5)), Predicate.TimeWindow(0, 0, setOf(7)), Predicate.TimeWindow(0, 1439, setOf(1))))
    }

    @Test
    fun editing_keepsTheId_andNewRulesGetANewOne() {
        assertEquals("r1", saved(RuleDraft.of(bank).copy(name = "Bank 2")).id)
        assertEquals("new-id", saved(draft(Predicate.ForwardAll())).id)
    }

    @Test
    fun matchAny_isKept() {
        assertEquals(Match.ANY, saved(draft(Predicate.ForwardAll()).copy(match = Match.ANY)).match)
    }

    @Test
    fun of_toRule_roundTripsTheGoldenModel() {
        val rule = saved(RuleDraft.of(bank))
        assertEquals(bank, rule)
        // Same bytes as RuleJsonTest's golden string: the editor doesn't change the format.
        val golden =
            """[{"id":"r1","name":"Bank","enabled":true,"predicates":[""" +
                """{"type":"containsKeyword","keyword":"OTP","enabled":true},""" +
                """{"type":"fromNumber","number":"+27 82 555 0100","enabled":false},""" +
                """{"type":"regex","pattern":"\\d{6}","enabled":true},""" +
                """{"type":"senderName","name":"Alice","enabled":true},""" +
                """{"type":"timeWindow","startMinutes":1320,"endMinutes":120,"days":[5,6],"enabled":true},""" +
                """{"type":"forwardAll","enabled":true}],"match":"all"}]"""
        assertEquals(golden, encodeRules(listOf(rule)))
        assertEquals(listOf(rule), decodeRules(golden))
    }

    @Test
    fun savedInvalidRegex_roundTripsThroughTheStoredFormat() {
        val rule = saved(draft(Predicate.Regex("("), Predicate.ForwardAll(), name = "X"))
        val json = encodeRules(listOf(rule))
        assertTrue(json, json.contains("""{"type":"regex","pattern":"(","enabled":false}"""))
        val back = decodeRules(json).single()
        assertEquals(rule, back)
        // Re-opening it in the editor still flags the pattern.
        assertTrue(RuleDraft.predicateIssue(RuleDraft.of(back).predicates[0]) is PredicateIssue.PatternInvalid)
    }

    @Test
    fun upsert_replacesInPlace_orAppends() {
        val a = Rule("a", "A", true, listOf(Predicate.ForwardAll()))
        val b = Rule("b", "B", true, listOf(Predicate.ForwardAll()))
        val c = Rule("c", "C", true, listOf(Predicate.ForwardAll()))
        val b2 = b.copy(name = "B2", match = Match.ANY)
        assertEquals(listOf(a, b2, c), upsertRule(listOf(a, b, c), b2))
        assertEquals(listOf(a, b, c), upsertRule(listOf(a, b), c))
        assertEquals(listOf(a), upsertRule(emptyList(), a))
    }

    @Test
    fun withEnabled_togglesEveryType() {
        for (p in bank.predicates) {
            assertFalse(p.withEnabled(false).enabled)
            assertTrue(p.withEnabled(true).enabled)
            assertEquals(p, p.withEnabled(p.enabled))
        }
    }

    @Test
    fun draftJson_roundTrips_includingEmptyAndInvalid() {
        val drafts = listOf(
            RuleDraft(),
            RuleDraft.of(bank),
            draft(Predicate.Regex("("), Predicate.FromNumber(""), name = "").copy(match = Match.ANY, enabled = false),
        )
        for (d in drafts) assertEquals(d, RuleDraft.decode(d.encode()))
    }
}
