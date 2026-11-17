package dev.smsforwarder.telegram

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Outcome of the most recent encrypted send (an SMS or the setup test), shown
 * in the Config screen (Specification §6 step 7, §7).
 *
 * Process memory only — never persisted (Specification §8: no forwarding
 * outcomes, logs or history on disk) — and it never holds SMS content.
 */
class DeliveryStatus {

    sealed interface Last {
        data object None : Last
        data class Sent(val atMillis: Long) : Last
        data class Failed(val atMillis: Long, val reason: String) : Last

        /** Telegram rejected the encrypted message and the failure notice went out (§7). */
        data class RejectedNoticeSent(val atMillis: Long, val reason: String) : Last

        /** Telegram rejected the encrypted message and the failure notice failed too (§7). */
        data class RejectedNoticeFailed(val atMillis: Long, val reason: String, val noticeReason: String) : Last
    }

    private val _last = MutableStateFlow<Last>(Last.None)
    val last: StateFlow<Last> = _last.asStateFlow()

    fun record(outcome: TelegramSender.Outcome, nowMillis: Long = System.currentTimeMillis()) {
        _last.value = when (outcome) {
            TelegramSender.Outcome.Sent -> Last.Sent(nowMillis)
            is TelegramSender.Outcome.Failed -> Last.Failed(nowMillis, describe(outcome.error))
            is TelegramSender.Outcome.Rejected ->
                if (outcome.noticeSent) {
                    Last.RejectedNoticeSent(nowMillis, describe(outcome.rejection))
                } else {
                    Last.RejectedNoticeFailed(nowMillis, describe(outcome.rejection), describe(outcome.notice))
                }
        }
    }

    /** An unexpected error dropped the SMS. No exception text: it could hold content. */
    fun recordInternalError(nowMillis: Long = System.currentTimeMillis()) {
        _last.value = Last.Failed(nowMillis, INTERNAL_ERROR)
    }

    companion object {
        const val INTERNAL_ERROR = "Internal error; the SMS was dropped"

        /** Human-readable explanation of a Bot API outcome. */
        fun describe(result: TelegramClient.Result<*>): String = when (result) {
            is TelegramClient.Result.Ok -> "OK"
            is TelegramClient.Result.RetryAfter ->
                "Telegram rate limit (retry after ${result.seconds}s)"
            is TelegramClient.Result.Unauthorized ->
                "Bot token rejected — check it in @BotFather (${result.description})"
            is TelegramClient.Result.Forbidden ->
                "The bot can't message you — send it /start or unblock it (${result.description})"
            is TelegramClient.Result.BadRequest ->
                "Telegram refused the request (${result.description})"
            is TelegramClient.Result.NetworkError ->
                "Can't reach Telegram (${result.description})"
        }
    }
}
