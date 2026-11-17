package dev.smsforwarder.sms

import dev.smsforwarder.crypto.NonceSource
import dev.smsforwarder.crypto.SecureRandomNonceSource
import dev.smsforwarder.crypto.UrlBudget
import dev.smsforwarder.domain.Sms
import dev.smsforwarder.persistence.ConfigRepository
import dev.smsforwarder.persistence.RuleRepository
import dev.smsforwarder.rules.ContactNameLookup
import dev.smsforwarder.rules.RuleEngine
import dev.smsforwarder.telegram.DeliveryStatus
import dev.smsforwarder.telegram.EncryptedMessageBuilder
import dev.smsforwarder.telegram.MessageFormatter
import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramSender
import java.time.ZoneId

/**
 * The forwarding flow of Specification §6, steps 2–7, for one in-memory SMS:
 * gate → rules → plaintext parts → encrypted buttons → send (§7 policy) →
 * [DeliveryStatus]. SMS content exists only as ciphertext once it leaves
 * this class, and nothing here logs or persists anything.
 *
 * No `android.*` imports, so the whole pipeline is tested on the host;
 * [SmsReceiver] only builds the [Sms] and calls [forward].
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
) {

    /** @return the send outcome, or null when the SMS was dropped before sending. */
    suspend fun forward(sms: Sms): TelegramSender.Outcome? {
        // Specification §6 step 2, §12.1 "Fail closed": the switch is on and the
        // token, chat id, key and Mini App URL are all valid, or the SMS is
        // dropped silently.
        val ready = config.readyToForward() ?: return null
        // Unreadable stored rules evaluate as no rules: fail closed (Specification §5.2).
        val zone = zone()
        if (!engine.evaluate(rules.currentForEvaluation(), sms, contacts, zone)) return null
        val parts = MessageFormatter.smsParts(
            from = sms.from,
            body = sms.body,
            timestampMillis = sms.timestamp,
            budget = UrlBudget.partBudget(ready.miniAppUrl.value),
            zone = zone,
        )
        val buttons = EncryptedMessageBuilder.build(parts, ready.key, ready.miniAppUrl, nonces)
        val outcome = sender.sendEncrypted(ready.token, ready.chatId, EncryptedKind.SMS, buttons)
        status.record(outcome)
        return outcome
    }
}
