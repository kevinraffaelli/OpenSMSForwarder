package dev.smsforwarder.telegram

import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramClient.Result
import dev.smsforwarder.telegram.TelegramClient.WebAppButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible

/**
 * Sends one encrypted message with at most one quick retry, then the failure
 * notice if Telegram rejected it (Specification §6, §7).
 *
 * The buttons live only in memory for the duration of this call — nothing is
 * queued or written to disk — so a send that still fails is dropped.
 *
 * Both operations are injected (production: [TelegramClient.sendEncrypted]
 * and [TelegramClient.sendFailureNotice]) so tests can fake them.
 */
class TelegramSender(
    private val sendEncryptedOnce: (token: String, chatId: Long, kind: EncryptedKind, buttons: List<WebAppButton>) -> Result<Unit>,
    private val sendNoticeOnce: (token: String, chatId: Long) -> Result<Unit>,
) {

    /** The final result of one encrypted send. Holds no SMS content. */
    sealed interface Outcome {
        data object Sent : Outcome

        /** Not delivered, and no notice: 401/403/404, a long 429, or the network. */
        data class Failed(val error: Result<Unit>) : Outcome

        /** Telegram rejected the message (a 400); [notice] is the failure notice's own result. */
        data class Rejected(val rejection: Result.BadRequest, val notice: Result<Unit>) : Outcome {
            val noticeSent: Boolean get() = notice is Result.Ok
        }
    }

    suspend fun sendEncrypted(
        token: String,
        chatId: Long,
        kind: EncryptedKind,
        buttons: List<WebAppButton>,
    ): Outcome {
        val final = withRetry { sendEncryptedOnce(token, chatId, kind, buttons) }
        return when (final) {
            is Result.Ok -> Outcome.Sent
            // Specification §7: exactly one notice, never retried, whether the 400
            // came first or after a retry.
            is Result.BadRequest -> Outcome.Rejected(final, io { sendNoticeOnce(token, chatId) })
            else -> Outcome.Failed(final)
        }
    }

    /** Specification §7: network error → 1 s, retry once; 429 ≤ 3 s → wait, retry once. */
    private suspend fun withRetry(once: () -> Result<Unit>): Result<Unit> {
        val first = io(once)
        val waitMs = when (first) {
            is Result.NetworkError -> NETWORK_RETRY_DELAY_MS
            is Result.RetryAfter -> first.seconds * 1_000L
            else -> return first
        }
        if (waitMs > MAX_RETRY_WAIT_MS) return first
        delay(waitMs)
        return io(once)
    }

    private suspend fun io(block: () -> Result<Unit>) = runInterruptible(Dispatchers.IO) { block() }

    companion object {
        const val NETWORK_RETRY_DELAY_MS = 1_000L

        /** Longer waits would outlive the SMS broadcast's time budget. */
        const val MAX_RETRY_WAIT_MS = 3_000L
    }
}
