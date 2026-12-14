package dev.smsforwarder.notify

import android.app.Notification
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import dev.smsforwarder.SmsForwarderApp
import dev.smsforwarder.di.AppContainer
import dev.smsforwarder.domain.Sms
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Reads the message notifications of the phone's default messaging app and of
 * WhatsApp (Specification §14, docs/DECISIONS.md D13), for messages that never
 * raise `SMS_RECEIVED`: RCS, and the code SMS Android 17 withholds.
 *
 * It is driven by Android's callbacks only: no polling and no work of its own
 * between messages. Android binds the service while the owner has granted
 * notification access, which is this feature's only switch.
 *
 * Every other app's notification is dropped on its package name, before
 * anything in it is read. Like [dev.smsforwarder.sms.SmsReceiver] it persists
 * nothing and logs nothing: it builds in-memory [Sms] values and hands them to
 * the forwarder, which sends them only encrypted (or drops them).
 */
class MessageNotificationListener : NotificationListenerService() {

    private var defaultSmsPackage: String? = null
    private var defaultSmsPackageReadAt = 0L

    override fun onListenerConnected() {
        val container = container() ?: return
        val showing = try {
            activeNotifications
        } catch (_: RuntimeException) {
            null
        }.orEmpty()
        // What is already on screen arrived while nothing was listening: it is
        // marked as handled, not forwarded (Specification §14.2).
        container.notificationIntake.connected(
            System.currentTimeMillis(),
            showing.mapNotNull { read(it)?.second },
        )
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val container = container() ?: return
        val (source, notification) = read(sbn) ?: return
        for (sms in container.notificationIntake.newMessages(notification, source)) {
            container.appScope.launch { forward(container, sms) }
        }
    }

    /** The notification as the intake sees it, or null for a package that is not read. */
    private fun read(sbn: StatusBarNotification): Pair<Sms.Source, MessageNotification>? {
        // Specification §14.1: the package decides first, so no other app's
        // notification content is ever looked at.
        val source = NotificationIntake.sourceFor(sbn.packageName, defaultSmsPackage()) ?: return null
        return try {
            val n = sbn.notification ?: return null
            val extras = n.extras
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            val user = style?.user
            val lines = style?.messages.orEmpty().map { message ->
                val person = message.person
                MessageNotification.Line(
                    sender = if (person == null || isUser(person, user)) null else person.name?.toString().orEmpty(),
                    text = message.text?.toString(),
                    timeMillis = message.timestamp,
                )
            }
            val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
            source to MessageNotification(
                packageName = sbn.packageName,
                key = sbn.key,
                postTimeMillis = sbn.postTime,
                isGroupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                isOngoing = sbn.isOngoing,
                category = n.category,
                title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                text = text?.toString(),
                lines = lines,
            )
        } catch (_: RuntimeException) {
            null // An unreadable notification is skipped; nothing is logged.
        }
    }

    /** A `MessagingStyle` lists the phone user's own replies too; those are never forwarded. */
    private fun isUser(person: Person, user: Person?): Boolean {
        user ?: return false
        return (person.key != null && person.key == user.key) ||
            (person.uri != null && person.uri == user.uri)
    }

    /** The default messaging app, looked up at most once a minute. */
    private fun defaultSmsPackage(): String? {
        val now = System.currentTimeMillis()
        if (defaultSmsPackageReadAt == 0L || now - defaultSmsPackageReadAt > DEFAULT_APP_CACHE_MS) {
            defaultSmsPackage = try {
                Telephony.Sms.getDefaultSmsPackage(this)
            } catch (_: RuntimeException) {
                null
            }
            defaultSmsPackageReadAt = now
        }
        return defaultSmsPackage
    }

    private suspend fun forward(container: AppContainer, sms: Sms) {
        try {
            container.forwarder.forward(sms)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Dropped. Nothing is logged per message, not even exception text,
            // which could carry content (ProjectDescription: no forwarding history).
            container.deliveryStatus.recordInternalError()
        }
    }

    private fun container(): AppContainer? = (applicationContext as? SmsForwarderApp)?.container

    companion object {
        private const val DEFAULT_APP_CACHE_MS = 60_000L
    }
}
