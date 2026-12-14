package dev.smsforwarder.sms

import dev.smsforwarder.crypto.NonceSource
import dev.smsforwarder.crypto.SecureRandomNonceSource
import dev.smsforwarder.crypto.UrlBudget
import dev.smsforwarder.domain.Sms
import dev.smsforwarder.notify.RecentMessages
import dev.smsforwarder.persistence.ConfigRepository
import dev.smsforwarder.persistence.RuleRepository
import dev.smsforwarder.rules.ContactNameLookup
import dev.smsforwarder.rules.RuleEngine
import dev.smsforwarder.telegram.DeliveryStatus
import dev.smsforwarder.telegram.EncryptedMessageBuilder
import dev.smsforwarder.telegram.MessageFormatter
import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramSender
import kotlinx.coroutines.delay
import java.time.ZoneId

/**
 * The forwarding flow of Specification §6, steps 2–7, for one in-memory
 * message: gate → rules → plaintext parts → encrypted buttons → send (§7
 * policy) → [DeliveryStatus]. Message content exists only as ciphertext once
 * it leaves this class, and nothing here logs or persists anything.
 *
 * The message is an SMS from [SmsReceiver] or one read from a notification
 * (Specification §14); [recent] keeps an SMS and the messaging app's
 * notification about it from both being forwarded (§14.4).
 *
 * No `android.*` imports, so the whole pipeline is tested on the host; the
 * receiver and the notification listener only build the [Sms] and call
 * [forward].
 */
class Forwarder(
    private val config: ConfigRepository,
    private val rules: RuleRepository,
    private val engine: RuleEngine,
    private val contacts: ContactNameLookup,
    private val sender: TelegramSender,
    private val status: DeliveryStatus,
    private val nonces: NonceSource = SecureRandomNonceSource,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val recent: RecentMessages = RecentMessages(),
) {

    /** @return the send outcome, or null when the message was dropped before sending. */
    suspend fun forward(sms: Sms): TelegramSender.Outcome? {
        // Specification §14.4: an SMS and the messaging app's notification about
        // it are one message. Whichever path comes first takes it.
        when (sms.source) {
            Sms.Source.SMS -> {
                if (recent.takeClaim(sms.body)) return null
                recent.noteSms(sms.body)
            }
            Sms.Source.MESSAGES -> {
                // The SMS path has the number and the whole text, so it goes first.
                delay(NOTIFICATION_GRACE_MS)
                if (recent.takeSms(sms.body)) return null
            }
            Sms.Source.WHATSAPP -> Unit // Never also an SMS.
        }
        // Specification §6 step 2, §12.1 "Fail closed": the switch is on and the
        // token, chat id, key and Mini App URL are all valid, or the SMS is
        // dropped silently.
        val ready = config.readyToForward() ?: return null
        // Unreadable stored rules evaluate as no rules: fail closed (Specification §5.2).
        val zone = zone()
        if (!engine.evaluate(rules.currentForEvaluation(), sms, contacts, zone)) return null
        // Claimed before the send: an SMS handed over late (Android 17 withholds
        // some for three hours) is then not forwarded a second time (§14.4).
        if (sms.source == Sms.Source.MESSAGES) recent.claim(sms.body)
        val parts = MessageFormatter.smsParts(
            from = sms.from,
            body = sms.body,
            timestampMillis = sms.timestamp,
            budget = UrlBudget.partBudget(ready.miniAppUrl.value),
            zone = zone,
            source = sms.source,
        )
        val buttons = EncryptedMessageBuilder.build(parts, ready.key, ready.miniAppUrl, nonces)
        val outcome = sender.sendEncrypted(ready.token, ready.chatId, EncryptedKind.SMS, buttons)
        status.record(outcome)
        return outcome
    }

    companion object {
        /**
         * How long a message read from the messaging app's notification waits
         * for the same message to arrive as an SMS (Specification §14.4).
         */
        const val NOTIFICATION_GRACE_MS = 5_000L
    }
}
