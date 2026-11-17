package dev.smsforwarder.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import dev.smsforwarder.SmsForwarderApp
import dev.smsforwarder.di.AppContainer
import dev.smsforwarder.domain.Sms
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * SMS_RECEIVED receiver — the event-driven trigger for the whole app
 * (ProjectDescription.md: "No polling"). It is declared in the manifest, so
 * Android starts the process for every incoming SMS; no long-running service
 * is needed (Specification §9).
 *
 * The work runs in [AppContainer.appScope]; the broadcast is held via
 * [goAsync] for at most [BROADCAST_BUDGET_MS], so a slow network can't trip the
 * receiver time limit (a send still running then carries on in the scope).
 *
 * The receiver does NOT persist the SMS (Specification §8). It builds an
 * in-memory [Sms] and hands it to [Forwarder], which sends it only encrypted
 * (or drops it). A failed send is dropped per §7's no-buffering rule, and
 * nothing is logged per SMS.
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val from = messages[0].displayOriginatingAddress ?: messages[0].originatingAddress ?: ""
        val body = messages.joinToString(separator = "") { it.displayMessageBody ?: it.messageBody ?: "" }
        val timestamp = messages.maxOf { it.timestampMillis.takeIf { it > 0 } ?: System.currentTimeMillis() }

        val container = (context.applicationContext as? SmsForwarderApp)?.container ?: return
        val sms = Sms(from = from, body = body, timestamp = timestamp)

        val pending = goAsync()
        val work = container.appScope.launch { forward(container, sms) }
        container.appScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_BUDGET_MS) { work.join() }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun forward(container: AppContainer, sms: Sms) {
        try {
            container.forwarder.forward(sms)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Dropped. Nothing is logged per SMS, not even exception text, which
            // could carry content (ProjectDescription: no forwarding history).
            container.deliveryStatus.recordInternalError()
        }
    }

    companion object {
        /** Stay under the ~10 s limit for holding a broadcast via goAsync(). */
        private const val BROADCAST_BUDGET_MS = 9_000L
    }
}
