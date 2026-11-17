package dev.smsforwarder.ui

import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.rules.RuleDraft
import dev.smsforwarder.rules.RuleDraft.DraftError
import dev.smsforwarder.rules.RuleDraft.DraftWarning
import dev.smsforwarder.rules.RuleDraft.PredicateIssue
import java.util.Locale

// Pure wording for the rule list and editor (Specification §5): no android.* or
// Compose imports, so it is host-tested (RuleTextTest).

/** Something a rule card flags (Specification §5.2, §5.3, §9). */
enum class RuleBadge { INVALID_REGEX, NEVER_MATCHES, NEEDS_CONTACTS }

/** The six predicate types, in the editor's "Add condition" order. */
enum class PredicateType { KEYWORD, FROM_NUMBER, REGEX, SENDER_NAME, TIME_WINDOW, FORWARD_ALL }

object RuleText {

    const val NEVER_MATCHES = "This rule never matches: turn on at least one condition."
    const val NUMBER_HINT = "Enter it as the SMS shows it (+27… and 0… are different)."
    const val CONTACTS_HINT =
        "Needs the contacts permission. Without it this condition never matches."
    const val FORWARD_ALL_NOTE = "Matches every SMS."
    const val ENDS_NEXT_DAY = "Ends next day"

    private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    /** ISO weekday 1..7 → "Mon".."Sun". */
    fun dayName(day: Int): String = DAY_NAMES[day - 1]

    fun matchLabel(match: Match): String = when (match) {
        Match.ALL -> "All"
        Match.ANY -> "Any"
    }

    fun matchExplanation(match: Match): String = when (match) {
        Match.ALL -> "Forward when every condition that is on matches."
        Match.ANY -> "Forward when at least one condition that is on matches."
    }

    fun typeOf(p: Predicate): PredicateType = when (p) {
        is Predicate.ContainsKeyword -> PredicateType.KEYWORD
        is Predicate.FromNumber -> PredicateType.FROM_NUMBER
        is Predicate.Regex -> PredicateType.REGEX
        is Predicate.SenderName -> PredicateType.SENDER_NAME
        is Predicate.TimeWindow -> PredicateType.TIME_WINDOW
        is Predicate.ForwardAll -> PredicateType.FORWARD_ALL
    }

    fun typeLabel(type: PredicateType): String = when (type) {
        PredicateType.KEYWORD -> "Contains keyword"
        PredicateType.FROM_NUMBER -> "From number"
        PredicateType.REGEX -> "Regex"
        PredicateType.SENDER_NAME -> "Sender name"
        PredicateType.TIME_WINDOW -> "Time window"
        PredicateType.FORWARD_ALL -> "Every SMS"
    }

    /** A new, empty predicate of [type], enabled; a time window starts as every day, all day. */
    fun newPredicate(type: PredicateType): Predicate = when (type) {
        PredicateType.KEYWORD -> Predicate.ContainsKeyword("")
        PredicateType.FROM_NUMBER -> Predicate.FromNumber("")
        PredicateType.REGEX -> Predicate.Regex("")
        PredicateType.SENDER_NAME -> Predicate.SenderName("")
        PredicateType.TIME_WINDOW -> Predicate.TimeWindow(startMinutes = 9 * 60, endMinutes = 17 * 60, days = (1..5).toSet())
        PredicateType.FORWARD_ALL -> Predicate.ForwardAll()
    }

    /** Minutes since midnight → "HH:mm". */
    fun formatMinutes(minutes: Int): String = String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60)

    /**
     * ISO weekdays → "Every day", "Mon–Fri" for a run of three or more, or
     * "Mon, Wed". Values outside 1..7 are ignored, as by the engine (§5.3).
     */
    fun formatDays(days: Set<Int>): String {
        val sorted = days.filter { it in 1..7 }.sorted()
        if (sorted.isEmpty()) return "No days"
        if (sorted.size == 7) return "Every day"
        val runs = mutableListOf<IntRange>()
        for (d in sorted) {
            val last = runs.lastOrNull()
            if (last != null && last.last == d - 1) runs[runs.lastIndex] = last.first..d else runs += d..d
        }
        return runs.joinToString(", ") { r ->
            when (r.last - r.first) {
                0 -> dayName(r.first)
                1 -> "${dayName(r.first)}, ${dayName(r.last)}"
                else -> "${dayName(r.first)}–${dayName(r.last)}"
            }
        }
    }

    /** One condition, short (used in both the card summary and the editor list). */
    fun describe(p: Predicate): String = when (p) {
        is Predicate.ContainsKeyword -> "Keyword \"${p.keyword}\""
        is Predicate.FromNumber -> "From ${p.number}"
        is Predicate.Regex -> "Regex ${p.pattern}"
        is Predicate.SenderName -> "Sender ${p.name}"
        is Predicate.TimeWindow ->
            "${formatDays(p.days)} ${formatMinutes(p.startMinutes)}–${formatMinutes(p.endMinutes)}" +
                if (p.endMinutes < p.startMinutes) " (next day)" else ""
        is Predicate.ForwardAll -> "Every SMS"
    }

    /** The card's one-line summary of the enabled conditions. */
    fun summary(rule: Rule): String {
        val on = rule.predicates.filter { it.enabled }
        return if (on.isEmpty()) "No conditions on" else on.joinToString(" · ") { describe(it) }
    }

    fun badges(rule: Rule): List<RuleBadge> = buildList {
        if (rule.predicates.any { RuleDraft.isInvalidRegex(it) }) add(RuleBadge.INVALID_REGEX)
        if (rule.enabled && rule.predicates.none { it.enabled }) add(RuleBadge.NEVER_MATCHES)
        if (rule.predicates.any { it is Predicate.SenderName && it.enabled }) add(RuleBadge.NEEDS_CONTACTS)
    }

    fun badgeText(badge: RuleBadge): String = when (badge) {
        RuleBadge.INVALID_REGEX -> "Invalid regex, turned off"
        RuleBadge.NEVER_MATCHES -> "Never matches: no condition is on"
        RuleBadge.NEEDS_CONTACTS -> "Needs the contacts permission"
    }

    fun issueText(issue: PredicateIssue): String = when (issue) {
        PredicateIssue.KeywordBlank -> "Enter a keyword."
        PredicateIssue.NumberEmpty -> "Enter a number or sender ID."
        PredicateIssue.SenderBlank -> "Enter a contact name."
        PredicateIssue.PatternBlank -> "Enter a pattern."
        is PredicateIssue.PatternInvalid -> "Invalid regex: ${issue.message}. It is saved turned off."
        PredicateIssue.TimeOutOfRange -> "Times must be between 00:00 and 23:59."
        PredicateIssue.NoDays -> "Choose at least one day."
    }

    fun errorText(error: DraftError): String = when (error) {
        DraftError.NameBlank -> "Enter a rule name."
        DraftError.NoPredicates -> "Add at least one condition."
        is DraftError.InPredicate -> "Condition ${error.index + 1}: ${issueText(error.issue)}"
    }

    fun warningText(warning: DraftWarning): String = when (warning) {
        is DraftWarning.InvalidRegexDisabled ->
            if (warning.count == 1) "1 invalid regex is saved turned off." else "${warning.count} invalid regexes are saved turned off."
        DraftWarning.NeverMatches -> NEVER_MATCHES
    }
}
