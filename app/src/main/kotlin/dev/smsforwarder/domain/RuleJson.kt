package dev.smsforwarder.domain

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * The JSON format of the stored rule list (Specification §8). Predicates carry a
 * `type` discriminator; unknown keys are ignored so a newer format can still be
 * read; defaults are encoded so the stored JSON is explicit.
 */
val RulesJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    classDiscriminator = "type"
}

private val RuleListSerializer = ListSerializer(Rule.serializer())

fun encodeRules(rules: List<Rule>): String =
    RulesJson.encodeToString(RuleListSerializer, rules)

/** @throws IllegalArgumentException (including SerializationException) on malformed JSON. */
fun decodeRules(raw: String): List<Rule> =
    RulesJson.decodeFromString(RuleListSerializer, raw)
