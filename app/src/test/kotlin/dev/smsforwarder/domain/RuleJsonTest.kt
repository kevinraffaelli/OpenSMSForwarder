package dev.smsforwarder.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Golden tests for the stored rules format (Specification §8). The unattended
 * phone keeps rules written by older builds, so these strings must not change
 * except compatibly.
 */
class RuleJsonTest {

    /** The format stored before `match` existed. */
    private val legacyJson = """
        [{"id":"r1","name":"Bank","enabled":true,"predicates":[
          {"type":"containsKeyword","keyword":"OTP","enabled":true},
          {"type":"fromNumber","number":"+27 82 555 0100","enabled":false},
          {"type":"regex","pattern":"\\d{6}","enabled":true},
          {"type":"senderName","name":"Alice","enabled":true},
          {"type":"timeWindow","startMinutes":1320,"endMinutes":120,"days":[5,6],"enabled":true},
          {"type":"forwardAll","enabled":true}
        ]},
        {"id":"r2","name":"Off","enabled":false,"predicates":[{"type":"forwardAll"}]}]
    """.trimIndent()

    private val model = listOf(
        Rule(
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
        ),
        Rule(id = "r2", name = "Off", enabled = false, predicates = listOf(Predicate.ForwardAll())),
    )

    @Test
    fun legacyFormat_decodes_withMatchAll() {
        val decoded = decodeRules(legacyJson)
        assertEquals(model, decoded)
        assertEquals(listOf(Match.ALL, Match.ALL), decoded.map { it.match })
    }

    @Test
    fun encoding_isStable() {
        val golden =
            """[{"id":"r1","name":"Bank","enabled":true,"predicates":[""" +
                """{"type":"containsKeyword","keyword":"OTP","enabled":true},""" +
                """{"type":"fromNumber","number":"+27 82 555 0100","enabled":false},""" +
                """{"type":"regex","pattern":"\\d{6}","enabled":true},""" +
                """{"type":"senderName","name":"Alice","enabled":true},""" +
                """{"type":"timeWindow","startMinutes":1320,"endMinutes":120,"days":[5,6],"enabled":true},""" +
                """{"type":"forwardAll","enabled":true}],"match":"all"},""" +
                """{"id":"r2","name":"Off","enabled":false,"predicates":[{"type":"forwardAll","enabled":true}],"match":"all"}]"""
        assertEquals(golden, encodeRules(model))
    }

    @Test
    fun matchAny_roundTrips() {
        val rules = listOf(model[0].copy(match = Match.ANY))
        val json = encodeRules(rules)
        assertEquals(true, json.contains(""""match":"any""""))
        assertEquals(rules, decodeRules(json))
    }

    @Test
    fun unknownKeys_areIgnored() {
        val json = """[{"id":"r","name":"n","enabled":true,"future":1,"predicates":[{"type":"forwardAll","x":2}]}]"""
        assertEquals(listOf(Rule("r", "n", true, listOf(Predicate.ForwardAll()))), decodeRules(json))
    }
}
