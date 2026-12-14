package dev.smsforwarder.notify

import dev.smsforwarder.domain.Sms

/**
 * A posted notification, reduced to what the intake needs (Specification
 * §14.2). The listener builds it, and only for the packages of
 * [NotificationIntake.sourceFor].
 */
data class MessageNotification(
    val packageName: String,
    /** The notification's key: one per conversation for the apps read here. */
    val key: String,
    val postTimeMillis: Long,
    val isGroupSummary: Boolean,
    val isOngoing: Boolean,
    val category: String?,
    val title: String?,
    /** The big text when there is one, otherwise the text. */
    val text: String?,
    /** The `MessagingStyle` messages, oldest first; empty for any other style. */
    val lines: List<Line> = emptyList(),
) {
    /** One message of a conversation. [sender] is null for the phone user's own message. */
    data class Line(val sender: String?, val text: String?, val timeMillis: Long)
}

/**
 * Turns the notifications of the two apps read here into in-memory messages
 * (Specification §14.1–§14.2), each one once: a notification is posted again
 * with every new message of its conversation and then still lists the earlier
 * ones.
 *
 * Nothing is persisted and no text is kept: per conversation it remembers the
 * time of the newest message it has handled, and hashes of the texts at that
 * time. Pure JVM, so it is tested on the host.
 */
class NotificationIntake(now: () -> Long = System::currentTimeMillis) {

    private class Seen(var time: Long, val hashesAtTime: MutableSet<Int>)

    /**
     * Messages older than this are history: the listener was not connected
     * when they arrived (Specification §14.2).
     */
    private var connectedAt: Long = now()

    /** Notification key → newest message handled. Access-ordered and bounded. */
    private val seen = object : LinkedHashMap<String, Seen>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Seen>?): Boolean =
            size > MAX_CONVERSATIONS
    }

    /**
     * The listener (re)connected at [atMillis]: what [showing] already lists
     * is marked as handled and nothing is forwarded for it.
     */
    @Synchronized
    fun connected(atMillis: Long, showing: List<MessageNotification>) {
        connectedAt = atMillis
        showing.forEach { candidates(it).forEach { candidate -> mark(it.key, candidate) } }
    }

    /** The messages [posted] brings that weren't handled before, oldest first. */
    @Synchronized
    fun newMessages(posted: MessageNotification, source: Sms.Source): List<Sms> {
        val fresh = candidates(posted).filter { isNew(posted.key, it) }
        fresh.forEach { mark(posted.key, it) }
        return fresh.map { candidate ->
            Sms(
                from = (candidate.line.sender ?: "").trim(),
                body = candidate.line.text ?: "",
                timestamp = candidate.line.timeMillis,
                source = source,
            )
        }
    }

    /** A message of a notification. [plain]: the notification's one text, with the post time. */
    private class Candidate(val line: MessageNotification.Line, val plain: Boolean)

    /** The incoming messages [n] carries, own replies and empty texts left out. */
    private fun candidates(n: MessageNotification): List<Candidate> {
        if (n.isGroupSummary || n.isOngoing) return emptyList()
        if (n.lines.isNotEmpty()) {
            return n.lines
                .filter { it.sender != null && !it.text.isNullOrBlank() }
                .map { if (it.timeMillis > 0) it else it.copy(timeMillis = n.postTimeMillis) }
                .sortedBy { it.timeMillis }
                .map { Candidate(it, plain = false) }
        }
        // Not a MessagingStyle: only a message notification counts (calls and
        // backups have other categories), and it carries one text.
        if (n.category != CATEGORY_MESSAGE || n.text.isNullOrBlank()) return emptyList()
        return listOf(Candidate(MessageNotification.Line(n.title ?: "", n.text, n.postTimeMillis), plain = true))
    }

    private fun isNew(key: String, candidate: Candidate): Boolean {
        val line = candidate.line
        val last = seen[key] ?: return line.timeMillis > connectedAt
        // A plain notification has no message times: posted again with the same
        // text, it is the same message.
        if (candidate.plain) return line.text.hashCode() !in last.hashesAtTime
        return line.timeMillis > last.time ||
            (line.timeMillis == last.time && line.text.hashCode() !in last.hashesAtTime)
    }

    private fun mark(key: String, candidate: Candidate) {
        val line = candidate.line
        val last = seen[key]
        when {
            last == null -> seen[key] = Seen(line.timeMillis, mutableSetOf(line.text.hashCode()))
            candidate.plain || line.timeMillis > last.time -> {
                last.time = maxOf(last.time, line.timeMillis)
                last.hashesAtTime.clear()
                last.hashesAtTime += line.text.hashCode()
            }
            line.timeMillis == last.time -> last.hashesAtTime += line.text.hashCode()
        }
    }

    companion object {
        /** `Notification.CATEGORY_MESSAGE`. */
        const val CATEGORY_MESSAGE = "msg"

        /** WhatsApp and WhatsApp Business (Specification §14.1). */
        val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        /** Conversations remembered. */
        const val MAX_CONVERSATIONS = 256

        /**
         * The source a package's notifications are read as, or null for every
         * package that is not read (Specification §14.1): the phone's default
         * messaging app and WhatsApp, nothing else.
         */
        fun sourceFor(packageName: String, defaultSmsPackage: String?): Sms.Source? = when {
            packageName in WHATSAPP_PACKAGES -> Sms.Source.WHATSAPP
            defaultSmsPackage != null && packageName == defaultSmsPackage -> Sms.Source.MESSAGES
            else -> null
        }
    }
}
