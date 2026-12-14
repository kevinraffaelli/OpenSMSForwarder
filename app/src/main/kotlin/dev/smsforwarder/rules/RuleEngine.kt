package dev.smsforwarder.rules

import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.Sms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.regex.PatternSyntaxException
import java.util.regex.Pattern as JavaPattern

/**
 * Rule engine (Specification §5). Each rule combines its enabled predicates
 * with `all` or `any` (§5.2); rules are OR'd together. The result is only the
 * verdict: the SMS is forwarded at most once, whichever rules matched.
 *
 * Pure JVM: contacts come through [ContactNameLookup] and the time zone is a
 * parameter, so the engine is unit-tested on the host.
 */
class RuleEngine {

    /** @return true when any enabled rule matches [sms] (Specification §5.2). */
    suspend fun evaluate(
        rules: List<Rule>,
        sms: Sms,
        contacts: ContactNameLookup,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = withContext(Dispatchers.Default) {
        rules.any { it.enabled && ruleMatches(it, sms, contacts, zone) }
    }

    private suspend fun ruleMatches(
        rule: Rule,
        sms: Sms,
        contacts: ContactNameLookup,
        zone: ZoneId,
    ): Boolean {
        val active = rule.predicates.filter { it.enabled }
        // Specification §5.2: a rule with no enabled predicates never matches.
        if (active.isEmpty()) return false
        return when (rule.match) {
            Match.ALL -> active.all { predicateMatches(it, sms, contacts, zone) }
            Match.ANY -> active.any { predicateMatches(it, sms, contacts, zone) }
        }
    }

    /** Specification §5.3. */
    private suspend fun predicateMatches(
        p: Predicate,
        sms: Sms,
        contacts: ContactNameLookup,
        zone: ZoneId,
    ): Boolean = when (p) {
        is Predicate.ContainsKeyword ->
            p.keyword.isNotBlank() && sms.body.contains(p.keyword, ignoreCase = true)

        is Predicate.FromNumber -> {
            val configured = normalizeNumber(p.number)
            configured.isNotEmpty() && normalizeNumber(sms.from).equals(configured, ignoreCase = true)
        }

        is Predicate.Regex -> regexMatches(p.pattern, sms.body)

        is Predicate.SenderName -> {
            // Specification §5.3, §14.3: a notification already shows the sender's
            // name, so it is compared as shown, without a contact lookup.
            val resolved = when (sms.source) {
                Sms.Source.SMS -> contacts.displayNameFor(sms.from)
                Sms.Source.MESSAGES, Sms.Source.WHATSAPP -> sms.from.takeIf { it.isNotBlank() }
            }
            resolved != null && resolved.trim().equals(p.name.trim(), ignoreCase = true)
        }

        is Predicate.TimeWindow -> timeWindowMatches(p, sms.timestamp, zone)

        is Predicate.ForwardAll -> true
    }

    /** Specification §5.3 `regex`: blank or invalid patterns give false and never throw. */
    private fun regexMatches(pattern: String, body: String): Boolean {
        if (pattern.isBlank()) return false
        return try {
            JavaPattern.compile(pattern).matcher(body).find()
        } catch (_: PatternSyntaxException) {
            false
        } catch (_: StackOverflowError) {
            // Deeply recursive patterns on long bodies; treat as no match.
            false
        }
    }

    companion object {
        private const val LAST_MINUTE = 24 * 60 - 1

        /**
         * Specification §5.3 `fromNumber`: strip `+`, whitespace, `-`, `(` and `)`.
         * Letters are kept so alphanumeric sender IDs (e.g. "MyBank") compare
         * as themselves; the comparison ignores case.
         */
        fun normalizeNumber(raw: String): String =
            raw.filterNot { it == '+' || it == '-' || it == '(' || it == ')' || it.isWhitespace() }

        /**
         * Specification §5.3 `timeWindow`, evaluated to the minute in [zone].
         * `start ≤ end` is an inclusive window within one day; `end < start`
         * starts on a configured day and ends the next day, and the part after
         * midnight belongs to the start day.
         */
        fun timeWindowMatches(p: Predicate.TimeWindow, timestamp: Long, zone: ZoneId): Boolean {
            val start = p.startMinutes
            val end = p.endMinutes
            if (start !in 0..LAST_MINUTE || end !in 0..LAST_MINUTE) return false
            val days = p.days.filter { it in 1..7 }.toSet()
            if (days.isEmpty()) return false

            val local = Instant.ofEpochMilli(timestamp).atZone(zone)
            val dow = local.dayOfWeek.value // ISO 1..7, Mon..Sun
            val minute = local.toLocalTime().toSecondOfDay() / 60

            return if (start <= end) {
                dow in days && minute in start..end
            } else {
                val previousDay = if (dow == 1) 7 else dow - 1
                (dow in days && minute >= start) || (previousDay in days && minute <= end)
            }
        }
    }
}
