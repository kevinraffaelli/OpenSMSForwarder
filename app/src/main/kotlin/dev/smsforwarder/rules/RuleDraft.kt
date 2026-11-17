package dev.smsforwarder.rules

import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.RulesJson
import kotlinx.serialization.Serializable
import java.util.regex.PatternSyntaxException
import java.util.regex.Pattern as JavaPattern

/**
 * A rule being edited on the Config screen (Specification §5.1, §5.3). Unlike
 * [Rule] it may have no predicates yet; [toRule] only builds a [Rule] once the
 * draft is valid, so a rule with zero predicates is never persisted (it would
 * make the whole stored list unreadable, §5.2 item 7).
 *
 * Predicates are the domain types themselves. An invalid regex isn't stored as
 * a flag: [toRule] saves it disabled, and the UI recomputes its validity with
 * [regexError] (the same java.util.regex the engine uses).
 *
 * Serializable so the editor can keep an open draft across configuration
 * changes ([encode] / [decode]). Never part of the on-disk format.
 */
@Serializable
data class RuleDraft(
    /** null for a new rule; an edited rule keeps its id (and position, [upsertRule]). */
    val id: String? = null,
    val name: String = "",
    val enabled: Boolean = true,
    val match: Match = Match.ALL,
    val predicates: List<Predicate> = emptyList(),
) {

    /** Why a predicate can't be used as typed (Specification §5.3). */
    sealed interface PredicateIssue {
        data object KeywordBlank : PredicateIssue
        data object NumberEmpty : PredicateIssue
        data object SenderBlank : PredicateIssue
        data object PatternBlank : PredicateIssue

        /** Not a save error: the predicate is saved disabled (§5.3 `regex`). */
        data class PatternInvalid(val message: String) : PredicateIssue
        data object TimeOutOfRange : PredicateIssue
        data object NoDays : PredicateIssue
    }

    /** Errors block saving. */
    sealed interface DraftError {
        data object NameBlank : DraftError
        data object NoPredicates : DraftError
        data class InPredicate(val index: Int, val issue: PredicateIssue) : DraftError
    }

    /** Warnings don't block saving. */
    sealed interface DraftWarning {
        /** That many invalid regex conditions will be saved turned off. */
        data class InvalidRegexDisabled(val count: Int) : DraftWarning

        /** An enabled rule with no enabled condition never matches (D4, §5.2 item 4). */
        data object NeverMatches : DraftWarning
    }

    data class DraftCheck(val errors: List<DraftError>, val warnings: List<DraftWarning>)

    sealed interface SaveResult {
        data class Saved(val rule: Rule) : SaveResult
        data class Invalid(val errors: List<DraftError>) : SaveResult
    }

    fun check(): DraftCheck {
        val errors = buildList {
            if (name.isBlank()) add(DraftError.NameBlank)
            if (predicates.isEmpty()) add(DraftError.NoPredicates)
            predicates.forEachIndexed { i, p ->
                val issue = predicateIssue(p)
                if (issue != null && issue !is PredicateIssue.PatternInvalid) add(DraftError.InPredicate(i, issue))
            }
        }
        val invalidRegexes = predicates.count { predicateIssue(it) is PredicateIssue.PatternInvalid }
        val warnings = buildList {
            if (invalidRegexes > 0) add(DraftWarning.InvalidRegexDisabled(invalidRegexes))
            if (enabled && predicates.isNotEmpty() && savedPredicates().none { it.enabled }) {
                add(DraftWarning.NeverMatches)
            }
        }
        return DraftCheck(errors, warnings)
    }

    /**
     * Builds the rule to store, or the reasons it can't be. Invalid regexes are
     * saved disabled (§5.3); [newId] is called only for a new rule.
     */
    fun toRule(newId: () -> String): SaveResult {
        val errors = check().errors
        if (errors.isNotEmpty()) return SaveResult.Invalid(errors)
        return SaveResult.Saved(
            Rule(
                id = id ?: newId(),
                name = name.trim(),
                enabled = enabled,
                predicates = savedPredicates(),
                match = match,
            )
        )
    }

    fun encode(): String = RulesJson.encodeToString(serializer(), this)

    private fun savedPredicates(): List<Predicate> = predicates.map {
        if (it is Predicate.Regex && it.enabled && regexError(it.pattern) != null) it.copy(enabled = false) else it
    }

    companion object {
        private const val LAST_MINUTE = 24 * 60 - 1

        fun of(rule: Rule): RuleDraft =
            RuleDraft(id = rule.id, name = rule.name, enabled = rule.enabled, match = rule.match, predicates = rule.predicates)

        fun decode(raw: String): RuleDraft = RulesJson.decodeFromString(serializer(), raw)

        /** The pattern's syntax error, or null if java.util.regex compiles it (as the engine does). */
        fun regexError(pattern: String): String? = try {
            JavaPattern.compile(pattern)
            null
        } catch (e: PatternSyntaxException) {
            val description = e.description ?: "Invalid pattern"
            if (e.index >= 0) "$description at position ${e.index + 1}" else description
        }

        /** Specification §5.3: inputs the engine would never match, or (regex) can't compile. */
        fun predicateIssue(p: Predicate): PredicateIssue? = when (p) {
            is Predicate.ContainsKeyword -> PredicateIssue.KeywordBlank.takeIf { p.keyword.isBlank() }
            is Predicate.FromNumber -> PredicateIssue.NumberEmpty.takeIf { RuleEngine.normalizeNumber(p.number).isEmpty() }
            is Predicate.Regex -> when {
                p.pattern.isBlank() -> PredicateIssue.PatternBlank
                else -> regexError(p.pattern)?.let { PredicateIssue.PatternInvalid(it) }
            }
            is Predicate.SenderName -> PredicateIssue.SenderBlank.takeIf { p.name.isBlank() }
            is Predicate.TimeWindow -> when {
                p.startMinutes !in 0..LAST_MINUTE || p.endMinutes !in 0..LAST_MINUTE -> PredicateIssue.TimeOutOfRange
                p.days.none { it in 1..7 } -> PredicateIssue.NoDays
                else -> null
            }
            is Predicate.ForwardAll -> null
        }

        /** True when [p] is a regex the engine can't compile (shown as an error badge). */
        fun isInvalidRegex(p: Predicate): Boolean =
            p is Predicate.Regex && p.pattern.isNotBlank() && regexError(p.pattern) != null
    }
}

/**
 * Replaces the rule with [rule]'s id in place, keeping its position, or appends
 * a new one, keeping creation order (Specification §5.2 item 1).
 */
fun upsertRule(rules: List<Rule>, rule: Rule): List<Rule> =
    if (rules.any { it.id == rule.id }) rules.map { if (it.id == rule.id) rule else it } else rules + rule

/** This predicate with its own switch set to [enabled] (Specification §5.2 item 2). */
fun Predicate.withEnabled(enabled: Boolean): Predicate = when (this) {
    is Predicate.ContainsKeyword -> copy(enabled = enabled)
    is Predicate.FromNumber -> copy(enabled = enabled)
    is Predicate.Regex -> copy(enabled = enabled)
    is Predicate.SenderName -> copy(enabled = enabled)
    is Predicate.TimeWindow -> copy(enabled = enabled)
    is Predicate.ForwardAll -> copy(enabled = enabled)
}
