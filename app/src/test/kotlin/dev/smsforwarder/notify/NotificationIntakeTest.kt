package dev.smsforwarder.notify

import dev.smsforwarder.domain.Sms
import dev.smsforwarder.notify.MessageNotification.Line
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Specification §14.1–§14.2: which notifications are read, and each message once. */
class NotificationIntakeTest {

    private val messages = "com.google.android.apps.messaging"
    private val connectedAt = 1_000_000L
    private val intake = NotificationIntake { connectedAt }

    private fun conversation(
        vararg lines: Line,
        key: String = "0|$messages|2|incoming:7|10158",
        packageName: String = messages,
        postTime: Long = connectedAt + 10_000,
        groupSummary: Boolean = false,
        ongoing: Boolean = false,
        category: String? = "msg",
        title: String? = null,
        text: String? = null,
    ) = MessageNotification(packageName, key, postTime, groupSummary, ongoing, category, title, text, lines.toList())

    private fun newFrom(n: MessageNotification, source: Sms.Source = Sms.Source.MESSAGES) =
        intake.newMessages(n, source)

    // --- §14.1: the two sources ---

    @Test
    fun onlyTheDefaultMessagingAppAndWhatsApp_areRead() {
        assertEquals(Sms.Source.MESSAGES, NotificationIntake.sourceFor(messages, messages))
        assertEquals(Sms.Source.WHATSAPP, NotificationIntake.sourceFor("com.whatsapp", messages))
        assertEquals(Sms.Source.WHATSAPP, NotificationIntake.sourceFor("com.whatsapp.w4b", messages))
        assertNull(NotificationIntake.sourceFor("com.example.bank", messages))
        assertNull(NotificationIntake.sourceFor("com.android.systemui", messages))
        // Another messaging app that is not the default one is not read.
        assertNull(NotificationIntake.sourceFor("com.samsung.android.messaging", messages))
        // No default messaging app known: WhatsApp only.
        assertNull(NotificationIntake.sourceFor(messages, null))
        assertEquals(Sms.Source.WHATSAPP, NotificationIntake.sourceFor("com.whatsapp", null))
    }

    // --- §14.2: what a notification gives ---

    @Test
    fun aNewMessage_becomesOneSms() {
        val time = connectedAt + 5_000
        val got = newFrom(conversation(Line("0825550104", "Your OTP is 778899", time)))

        assertEquals(listOf(Sms("0825550104", "Your OTP is 778899", time, Sms.Source.MESSAGES)), got)
    }

    @Test
    fun theSourceIsKept_andTheSenderIsTrimmed() {
        val time = connectedAt + 5_000
        val got = newFrom(conversation(Line("  Alice Smith ", "hi", time), packageName = "com.whatsapp"), Sms.Source.WHATSAPP)

        assertEquals(listOf(Sms("Alice Smith", "hi", time, Sms.Source.WHATSAPP)), got)
    }

    @Test
    fun aRepostedNotification_givesOnlyTheNewMessages() {
        val first = Line("Alice", "one", connectedAt + 1_000)
        val second = Line("Alice", "two", connectedAt + 2_000)
        val third = Line("Alice", "three", connectedAt + 3_000)

        assertEquals(listOf("one"), newFrom(conversation(first)).map { it.body })
        assertEquals(listOf("two"), newFrom(conversation(first, second)).map { it.body })
        // The same notification again, for example after a ranking update.
        assertEquals(emptyList<String>(), newFrom(conversation(first, second)).map { it.body })
        assertEquals(listOf("three"), newFrom(conversation(first, second, third)).map { it.body })
    }

    @Test
    fun severalNewMessagesAtOnce_comeOldestFirst() {
        val got = newFrom(
            conversation(
                Line("Alice", "second", connectedAt + 2_000),
                Line("Alice", "first", connectedAt + 1_000),
            )
        )

        assertEquals(listOf("first", "second"), got.map { it.body })
    }

    @Test
    fun twoMessagesInTheSameMillisecond_areBothGiven_once() {
        val time = connectedAt + 1_000
        val a = Line("Alice", "a", time)
        val b = Line("Alice", "b", time)

        assertEquals(listOf("a"), newFrom(conversation(a)).map { it.body })
        assertEquals(listOf("b"), newFrom(conversation(a, b)).map { it.body })
        assertEquals(emptyList<String>(), newFrom(conversation(a, b)).map { it.body })
    }

    @Test
    fun conversations_areKeptApart() {
        val time = connectedAt + 1_000
        assertEquals(1, newFrom(conversation(Line("Alice", "hi", time), key = "k1")).size)
        assertEquals(1, newFrom(conversation(Line("Bob", "hi", time), key = "k2")).size)
    }

    @Test
    fun thePhoneUsersOwnReplies_areNeverGiven() {
        val incoming = Line("Alice", "Are you there?", connectedAt + 1_000)
        val reply = Line(null, "Yes, my PIN is 4455", connectedAt + 2_000)

        assertEquals(listOf("Are you there?"), newFrom(conversation(incoming)).map { it.body })
        assertEquals(emptyList<String>(), newFrom(conversation(incoming, reply)).map { it.body })
    }

    @Test
    fun emptyTexts_areSkipped() {
        val got = newFrom(conversation(Line("Alice", "  ", connectedAt + 1_000), Line("Alice", null, connectedAt + 2_000)))

        assertTrue(got.isEmpty())
    }

    @Test
    fun groupSummariesAndOngoingNotifications_giveNothing() {
        val line = Line("Alice", "hi", connectedAt + 1_000)

        assertTrue(newFrom(conversation(line, groupSummary = true)).isEmpty())
        assertTrue(newFrom(conversation(line, ongoing = true)).isEmpty())
        // The same message in an ordinary notification is still new afterwards.
        assertEquals(1, newFrom(conversation(line)).size)
    }

    @Test
    fun aMessageWithoutATime_getsThePostTime() {
        val got = newFrom(conversation(Line("Alice", "hi", 0L), postTime = connectedAt + 7_000))

        assertEquals(listOf(connectedAt + 7_000), got.map { it.timestamp })
    }

    // --- Notifications that are not a MessagingStyle ---

    @Test
    fun aPlainMessageNotification_givesItsTitleAndText() {
        val n = conversation(title = "MyBank", text = "Your OTP is 4455", postTime = connectedAt + 4_000)

        assertEquals(listOf(Sms("MyBank", "Your OTP is 4455", connectedAt + 4_000, Sms.Source.MESSAGES)), newFrom(n))
        // Posted again unchanged: nothing new.
        assertTrue(newFrom(n).isEmpty())
    }

    @Test
    fun aPlainNotificationPostedAgainLater_isTheSameMessage_untilItsTextChanges() {
        val first = conversation(title = "MyBank", text = "Your OTP is 4455", postTime = connectedAt + 4_000)
        assertEquals(1, newFrom(first).size)

        // It has no message times, so a later post with the same text is not new.
        assertTrue(newFrom(first.copy(postTimeMillis = connectedAt + 9_000)).isEmpty())
        val changed = first.copy(postTimeMillis = connectedAt + 12_000, text = "Your OTP is 9911")
        assertEquals(listOf("Your OTP is 9911"), newFrom(changed).map { it.body })
    }

    @Test
    fun otherCategories_giveNothing() {
        // A call or a backup notification of WhatsApp has a title and a text too.
        assertTrue(newFrom(conversation(title = "Alice", text = "Incoming voice call", category = "call")).isEmpty())
        assertTrue(newFrom(conversation(title = "WhatsApp", text = "Backup in progress", category = "progress")).isEmpty())
        assertTrue(newFrom(conversation(title = "WhatsApp", text = "Checking for new messages", category = null)).isEmpty())
    }

    // --- Connecting ---

    @Test
    fun whatIsShowingWhenTheListenerConnects_isNotForwarded() {
        val old = Line("Alice", "old", connectedAt + 1_000)
        val shown = conversation(old)
        intake.connected(connectedAt + 5_000, listOf(shown))

        assertTrue(newFrom(shown).isEmpty())
        // A later message in that conversation is new.
        val later = Line("Alice", "new", connectedAt + 6_000)
        assertEquals(listOf("new"), newFrom(conversation(old, later)).map { it.body })
    }

    @Test
    fun messagesFromBeforeTheConnection_areHistory() {
        intake.connected(connectedAt + 5_000, emptyList())
        val history = Line("Alice", "sent earlier", connectedAt + 1_000)
        val fresh = Line("Alice", "sent now", connectedAt + 6_000)

        // A conversation first seen after connecting, whose notification still lists older messages.
        assertEquals(listOf("sent now"), newFrom(conversation(history, fresh)).map { it.body })
    }

    @Test
    fun onlyTheLatestConversations_areRemembered() {
        val time = connectedAt + 1_000
        assertEquals(1, newFrom(conversation(Line("Alice", "hi", time), key = "first")).size)
        repeat(NotificationIntake.MAX_CONVERSATIONS) {
            newFrom(conversation(Line("Bob", "hi", time), key = "k$it"))
        }

        // "first" was dropped, so its message counts as new again; a kept one doesn't.
        assertEquals(1, newFrom(conversation(Line("Alice", "hi", time), key = "first")).size)
        assertTrue(newFrom(conversation(Line("Bob", "hi", time), key = "k${NotificationIntake.MAX_CONVERSATIONS - 1}")).isEmpty())
    }
}
