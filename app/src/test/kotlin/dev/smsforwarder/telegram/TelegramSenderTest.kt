package dev.smsforwarder.telegram

import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramClient.Result
import dev.smsforwarder.telegram.TelegramClient.WebAppButton
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Specification §7: the retry policy and the failure notice. */
class TelegramSenderTest {

    private val buttons = listOf(WebAppButton("Read", "https://example.com/sms/#m=AQ"))
    private val ok = Result.Ok(Unit)
    private val rejected = Result.BadRequest("Bad Request: BUTTON_URL_INVALID")

    /** Records every call in order: "send" or "notice". */
    private class Fake(sends: List<Result<Unit>>, notices: List<Result<Unit>> = listOf(Result.Ok(Unit))) {
        val calls = mutableListOf<String>()
        private val sendQueue = ArrayDeque(sends)
        private val noticeQueue = ArrayDeque(notices)
        val sender = TelegramSender(
            sendEncryptedOnce = { _, _, _, _ -> calls += "send"; sendQueue.removeFirst() },
            sendNoticeOnce = { _, _ -> calls += "notice"; noticeQueue.removeFirst() },
        )
    }

    private suspend fun Fake.send() = sender.sendEncrypted("t", 1, EncryptedKind.SMS, buttons)

    @Test
    fun success_isSent_withoutNotice() = runTest {
        val fake = Fake(listOf(ok))

        assertEquals(TelegramSender.Outcome.Sent, fake.send())
        assertEquals(listOf("send"), fake.calls)
    }

    @Test
    fun retriesOnceAfterNetworkError() = runTest {
        val fake = Fake(listOf(Result.NetworkError("timeout"), ok))

        assertEquals(TelegramSender.Outcome.Sent, fake.send())
        assertEquals(listOf("send", "send"), fake.calls)
        assertEquals(TelegramSender.NETWORK_RETRY_DELAY_MS, currentTime)
    }

    @Test
    fun shortRetryAfterIsHonored() = runTest {
        val fake = Fake(listOf(Result.RetryAfter(2), ok))

        assertEquals(TelegramSender.Outcome.Sent, fake.send())
        assertEquals(listOf("send", "send"), fake.calls)
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun badRequest_sendsExactlyOneNotice() = runTest {
        val fake = Fake(listOf(rejected))

        val outcome = fake.send()

        assertEquals(TelegramSender.Outcome.Rejected(rejected, ok), outcome)
        assertTrue((outcome as TelegramSender.Outcome.Rejected).noticeSent)
        assertEquals(listOf("send", "notice"), fake.calls)
    }

    @Test
    fun badRequestAfterRetry_sendsTheNotice() = runTest {
        for (first in listOf(Result.NetworkError("timeout"), Result.RetryAfter(3))) {
            val fake = Fake(listOf(first, rejected))

            assertEquals(TelegramSender.Outcome.Rejected(rejected, ok), fake.send())
            assertEquals(listOf("send", "send", "notice"), fake.calls)
        }
    }

    @Test
    fun failedNotice_isReported_andNotRetried() = runTest {
        for (noticeError in listOf(Result.NetworkError("timeout"), Result.RetryAfter(1), Result.BadRequest("x"))) {
            val fake = Fake(listOf(rejected), notices = listOf(noticeError))

            val outcome = fake.send()

            assertEquals(TelegramSender.Outcome.Rejected(rejected, noticeError), outcome)
            assertFalse((outcome as TelegramSender.Outcome.Rejected).noticeSent)
            assertEquals(listOf("send", "notice"), fake.calls)
        }
    }

    @Test
    fun otherFailures_sendNoNotice() = runTest {
        val cases = listOf(
            listOf(Result.Unauthorized("Unauthorized")) to listOf("send"),
            listOf(Result.Forbidden("blocked")) to listOf("send"),
            listOf(Result.Unauthorized("Not Found")) to listOf("send"),
            listOf(Result.RetryAfter(4)) to listOf("send"),
            listOf(Result.NetworkError("timeout"), Result.NetworkError("still down")) to listOf("send", "send"),
        )
        for ((sends, expectedCalls) in cases) {
            val fake = Fake(sends)

            assertEquals(TelegramSender.Outcome.Failed(sends.last()), fake.send())
            assertEquals(expectedCalls, fake.calls)
        }
    }

    @Test
    fun retryAfterSecondNetworkError_noThirdAttempt() = runTest {
        val fake = Fake(listOf(Result.RetryAfter(1), Result.RetryAfter(1)))

        assertEquals(TelegramSender.Outcome.Failed(Result.RetryAfter(1)), fake.send())
        assertEquals(listOf("send", "send"), fake.calls)
    }
}
