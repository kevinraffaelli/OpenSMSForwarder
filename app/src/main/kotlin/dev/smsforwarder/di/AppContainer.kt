package dev.smsforwarder.di

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import dev.smsforwarder.contacts.ContactsResolver
import dev.smsforwarder.notify.NotificationIntake
import dev.smsforwarder.notify.RecentMessages
import dev.smsforwarder.persistence.ConfigRepository
import dev.smsforwarder.persistence.RuleRepository
import dev.smsforwarder.rules.RuleEngine
import dev.smsforwarder.sms.Forwarder
import dev.smsforwarder.telegram.DeliveryStatus
import dev.smsforwarder.telegram.TelegramClient
import dev.smsforwarder.telegram.TelegramSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

interface AppContainer {
    val ruleRepository: RuleRepository
    val configRepository: ConfigRepository
    val ruleEngine: RuleEngine
    val contactsResolver: ContactsResolver
    val telegramClient: TelegramClient
    val telegramSender: TelegramSender
    val deliveryStatus: DeliveryStatus
    val notificationIntake: NotificationIntake
    val forwarder: Forwarder
    val appScope: CoroutineScope
}

/**
 * The `rules` Preferences DataStore (Specification §8). The file name must stay
 * "rules" so rules stored by earlier builds are still found. A top-level
 * delegate keeps it to one instance per process, which DataStore requires.
 */
private val Context.rulesDataStore by preferencesDataStore(name = "rules")

/**
 * The `config` Preferences DataStore (Specification §8). The file name must
 * stay "config" so settings stored by earlier builds are still found, and this
 * must stay the only delegate for that file.
 */
private val Context.configDataStore by preferencesDataStore(name = "config")

class AppContainerImpl(private val appContext: Context) : AppContainer {

    override val appScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val configRepository: ConfigRepository =
        ConfigRepository(appContext.configDataStore)

    override val ruleRepository: RuleRepository =
        RuleRepository(appContext.rulesDataStore)

    override val ruleEngine: RuleEngine = RuleEngine()

    override val contactsResolver: ContactsResolver =
        ContactsResolver(appContext)

    override val telegramClient: TelegramClient = TelegramClient()

    override val telegramSender: TelegramSender =
        TelegramSender(telegramClient::sendEncrypted, telegramClient::sendFailureNotice)

    override val deliveryStatus: DeliveryStatus = DeliveryStatus()

    /** Which notification messages were already handled (Specification §14.2). In memory only. */
    override val notificationIntake: NotificationIntake = NotificationIntake()

    override val forwarder: Forwarder = Forwarder(
        config = configRepository,
        rules = ruleRepository,
        engine = ruleEngine,
        contacts = contactsResolver,
        sender = telegramSender,
        status = deliveryStatus,
        // One instance for both triggers, so an SMS and the notification about
        // it are forwarded once (Specification §14.4).
        recent = RecentMessages(),
    )
}
