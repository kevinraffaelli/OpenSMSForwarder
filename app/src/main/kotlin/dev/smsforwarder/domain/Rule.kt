package dev.smsforwarder.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * A single forwarder rule (Specification §5.1). With [match] = [Match.ALL] it
 * matches when every enabled predicate matches; with [Match.ANY], when at least
 * one does. A rule with no enabled predicates never matches (§5.2). Rules are
 * OR'd together.
 *
 * This class is the on-disk format (Specification §8): keep the field names and
 * @SerialNames, and give new fields defaults so stored JSON still decodes.
 */
@Serializable
data class Rule(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val predicates: List<Predicate>,
    /** Added after v1 shipped; absent in older JSON, hence the default (§5.1). */
    val match: Match = Match.ALL,
) {
    init { require(predicates.isNotEmpty()) { "Rule $id must have ≥1 predicate" } }
}

/** How a rule combines its enabled predicates (Specification §5.2). */
@Serializable
enum class Match {
    @SerialName("all") ALL,
    @SerialName("any") ANY,
}

@Serializable
@JsonClassDiscriminator("type")
sealed class Predicate {
    abstract val enabled: Boolean

    @Serializable
    @SerialName("containsKeyword")
    data class ContainsKeyword(
        val keyword: String,
        override val enabled: Boolean = true,
    ) : Predicate()

    @Serializable
    @SerialName("fromNumber")
    data class FromNumber(
        val number: String,
        override val enabled: Boolean = true,
    ) : Predicate()

    @Serializable
    @SerialName("regex")
    data class Regex(
        val pattern: String,
        override val enabled: Boolean = true,
    ) : Predicate()

    @Serializable
    @SerialName("senderName")
    data class SenderName(
        val name: String,
        override val enabled: Boolean = true,
    ) : Predicate()

    /** ISO weekdays 1..7 (Mon..Sun). end < start ⇒ window wraps to next day. */
    @Serializable
    @SerialName("timeWindow")
    data class TimeWindow(
        val startMinutes: Int,
        val endMinutes: Int,
        val days: Set<Int>,
        override val enabled: Boolean = true,
    ) : Predicate()

    @Serializable
    @SerialName("forwardAll")
    data class ForwardAll(
        override val enabled: Boolean = true,
    ) : Predicate()
}

/**
 * In-memory message seen by the rule engine (Specification §6 step 1). It is
 * an SMS, or a message read from a notification (Specification §14); in that
 * case [from] is the sender as the notification shows it, a name or a number.
 * Never persisted.
 */
data class Sms(
    val from: String,
    val body: String,
    val timestamp: Long,
    val source: Source = Source.SMS,
) {
    /** Where the message was read (Specification §14.1). */
    enum class Source {
        /** The `SMS_RECEIVED` broadcast. */
        SMS,

        /** A notification of the phone's default messaging app (RCS, MMS, a withheld SMS). */
        MESSAGES,

        /** A WhatsApp notification. */
        WHATSAPP,
    }
}
