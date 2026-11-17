package dev.smsforwarder.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.smsforwarder.di.AppContainer
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.crypto.UrlBudget
import dev.smsforwarder.persistence.ConfigItem
import dev.smsforwarder.persistence.Readiness
import dev.smsforwarder.persistence.RuleRepository
import dev.smsforwarder.persistence.RulesState
import dev.smsforwarder.persistence.ThemeMode
import dev.smsforwarder.rules.RuleDraft
import dev.smsforwarder.rules.upsertRule
import dev.smsforwarder.telegram.BotToken
import dev.smsforwarder.telegram.DeliveryStatus
import dev.smsforwarder.telegram.EncryptedMessageBuilder
import dev.smsforwarder.telegram.MessageFormatter
import dev.smsforwarder.telegram.MiniAppUrl
import dev.smsforwarder.telegram.TelegramClient
import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * State and actions for [ConfigScreen] and its two tabs. Built with
 * `remember(container)` and never cleared, so it starts no long-lived
 * collectors: every flow is `WhileSubscribed`.
 *
 * Secrets (Specification §12.1): the token and the key go in through
 * [saveToken] and [saveKey] and never come back out. The screens see only
 * whether each is set ([missingItems]) and the key's ID ([encryptionKeyId]).
 */
class ConfigViewModel(
    private val container: AppContainer,
) : ViewModel() {

    /** null while loading. Edits go through [RuleRepository.update], never this value. */
    val rulesState: StateFlow<RulesState?> =
        container.ruleRepository.state
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val forwardingEnabled: StateFlow<Boolean> =
        container.configRepository.forwardingEnabled
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** null while loading; empty when setup is complete (Specification §6 step 2). */
    val missingItems: StateFlow<Set<ConfigItem>?> =
        container.configRepository.missingItems
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** null while loading. Read from the same two flows the switch and the gate use. */
    val forwardingStatus: StateFlow<ForwardingStatus?> =
        combine(container.configRepository.forwardingEnabled, container.configRepository.missingItems) { on, missing ->
            ForwardingStatus.of(on, missing)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The stored key's ID, never the key (Specification §12.1). */
    val encryptionKeyId: StateFlow<String?> =
        container.configRepository.encryptionKeyId
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The stored Mini App URL (not a secret, Specification §13.6). */
    val miniAppUrl: StateFlow<String?> =
        container.configRepository.miniAppUrl
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val theme: StateFlow<ThemeMode> =
        container.configRepository.theme
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeMode.SYSTEM)

    val telegramChatId: StateFlow<Long?> =
        container.configRepository.telegramChatId
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val telegramChatLabel: StateFlow<String> =
        container.configRepository.telegramChatLabel
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    val lastDelivery: StateFlow<DeliveryStatus.Last> = container.deliveryStatus.last

    // Setup feedback, one note per card — memory only, never persisted.
    private val _botUsername = MutableStateFlow<String?>(null)
    val botUsername: StateFlow<String?> = _botUsername.asStateFlow()

    /** Token check and chat detection (Specification §4 steps 2–3). */
    private val _telegramNote = MutableStateFlow<String?>(null)
    val telegramNote: StateFlow<String?> = _telegramNote.asStateFlow()

    /** Key saved and the test message (§4 steps 4–5). */
    private val _encryptionNote = MutableStateFlow<String?>(null)
    val encryptionNote: StateFlow<String?> = _encryptionNote.asStateFlow()

    /** A refused **Forward SMS** switch (§12.1 "Fail closed"). */
    private val _statusNote = MutableStateFlow<String?>(null)
    val statusNote: StateFlow<String?> = _statusNote.asStateFlow()

    /** Turning on is refused by the repository unless setup is complete (Specification §12.1). */
    fun setForwardingEnabled(value: Boolean) = viewModelScope.launch {
        val config = container.configRepository
        if (config.setForwardingEnabled(value)) {
            _statusNote.value = null
            return@launch
        }
        val missing = (config.readiness() as? Readiness.NotReady)?.missing.orEmpty()
        _statusNote.value = "Can't turn on forwarding: finish setup first" +
            if (missing.isEmpty()) "." else " (${SetupText.describeMissing(missing)})."
    }

    /**
     * Saves a typed token and checks it with `getMe` (Specification §4 step 2).
     * A token that fails the §3 format check is refused before any request.
     *
     * @return null when saved (the screen then clears its field), or why not.
     */
    fun saveToken(typed: String): String? {
        val token = typed.trim()
        if (!BotToken.isValidFormat(token)) return SetupText.BAD_TOKEN
        _botUsername.value = null
        viewModelScope.launch { checkToken(token) }
        return null
    }

    private suspend fun checkToken(token: String) {
        container.configRepository.setTelegramToken(token)
        _telegramNote.value = "Checking the token…"
        when (val r = withContext(Dispatchers.IO) { container.telegramClient.getMe(token) }) {
            is TelegramClient.Result.Ok -> {
                _botUsername.value = r.value.username
                _telegramNote.value =
                    "Token OK. In Telegram, send /start to @${r.value.username}, then tap Detect chat."
            }
            else -> {
                _botUsername.value = null
                _telegramNote.value = DeliveryStatus.describe(r)
            }
        }
    }

    /**
     * Saves the Mini App URL after the §13.6 checks (Specification §4 step 4).
     *
     * @return null when saved, or why the URL was refused.
     */
    fun saveMiniAppUrl(typed: String): String? =
        when (val v = MiniAppUrl.validate(typed.trim())) {
            is MiniAppUrl.Validation.Invalid -> SetupText.describe(v.reason)
            is MiniAppUrl.Validation.Valid -> {
                viewModelScope.launch { container.configRepository.setMiniAppUrl(v.url) }
                null
            }
        }

    /**
     * Saves a typed key (Specification §4 step 4, §12.1). The field is
     * write-only: afterwards the screen shows only the key ID.
     *
     * @return null when saved (the screen then clears its field), or why not.
     */
    fun saveKey(typed: String): String? {
        val key = EncryptionKey.parse(typed) ?: return SetupText.BAD_KEY
        viewModelScope.launch {
            container.configRepository.setEncryptionKey(key)
            _encryptionNote.value =
                "Key saved · ID ${key.id}. The Mini App shows the same ID once you enter this key there."
        }
        return null
    }

    /**
     * Removes the stored key (Specification §12.1 "Changing the key"). The same
     * write turns **Forward SMS** off, so saving a new key never restarts
     * forwarding by itself.
     */
    fun removeKey() = viewModelScope.launch {
        container.configRepository.removeEncryptionKey()
        _statusNote.value = null
        _encryptionNote.value =
            "Key removed. Forward SMS is off. Save the new key (and enter it in the Mini App too), " +
                "send the test message, then turn Forward SMS on."
    }

    fun setTheme(mode: ThemeMode) = viewModelScope.launch {
        container.configRepository.setTheme(mode)
    }

    /** One-shot `getUpdates`: remembers the latest private chat that messaged the bot. */
    fun detectChat() = viewModelScope.launch {
        val token = container.configRepository.telegramToken()
        when (val r = withContext(Dispatchers.IO) { container.telegramClient.findLatestPrivateChat(token) }) {
            is TelegramClient.Result.Ok -> {
                val chat = r.value
                if (chat == null) {
                    _telegramNote.value =
                        "No message found. Send /start to your bot in Telegram, then tap Detect chat again."
                } else {
                    container.configRepository.setTelegramChat(chat.id, chat.label)
                    _telegramNote.value =
                        "Messages will go to ${chat.label}. Next: enter the Mini App URL and the key."
                }
            }
            else -> _telegramNote.value = DeliveryStatus.describe(r)
        }
    }

    /**
     * The setup test (Specification §4 step 5, §12.3): three full encrypted
     * parts, under the same retry and failure-notice policy as an SMS (§7).
     * It needs a complete setup, but not the **Forward SMS** switch.
     */
    fun sendTest() = viewModelScope.launch {
        val ready = when (val r = container.configRepository.readiness()) {
            is Readiness.Ready -> r
            is Readiness.NotReady -> {
                _encryptionNote.value = "Finish setup first (${SetupText.describeMissing(r.missing)})."
                return@launch
            }
        }
        _encryptionNote.value = "Sending the test message…"
        val buttons = withContext(Dispatchers.Default) {
            val parts = MessageFormatter.testParts(
                timestampMillis = System.currentTimeMillis(),
                budget = UrlBudget.partBudget(ready.miniAppUrl.value),
            )
            EncryptedMessageBuilder.build(parts, ready.key, ready.miniAppUrl)
        }
        val outcome = container.telegramSender.sendEncrypted(ready.token, ready.chatId, EncryptedKind.TEST, buttons)
        container.deliveryStatus.record(outcome)
        _encryptionNote.value = when (outcome) {
            TelegramSender.Outcome.Sent ->
                "Test message sent. In Telegram, open Part 1 (the Mini App asks for the key once), " +
                    "check that it shows key ID ${ready.key.id}, then open Part 3."
            is TelegramSender.Outcome.Failed -> DeliveryStatus.describe(outcome.error)
            is TelegramSender.Outcome.Rejected ->
                DeliveryStatus.describe(outcome.rejection) +
                    if (outcome.noticeSent) ". A failure notice was sent instead." else ". The failure notice failed too."
        }
    }

    // Rule edits are atomic read-modify-writes in the store (RuleRepository.update);
    // they do nothing while the stored rules are unreadable.
    /**
     * Stores a rule built by [RuleDraft.toRule]: an edited rule keeps its id and
     * position, a new one goes last (creation order, Specification §5.2).
     */
    fun saveRule(rule: Rule) = viewModelScope.launch {
        container.ruleRepository.update { upsertRule(it, rule) }
    }

    fun deleteRule(id: String) = viewModelScope.launch {
        container.ruleRepository.update { rules -> rules.filterNot { it.id == id } }
    }

    fun toggleRule(id: String) = viewModelScope.launch {
        container.ruleRepository.update { rules ->
            rules.map { if (it.id == id) it.copy(enabled = !it.enabled) else it }
        }
    }

    /** Deletes all stored rules; the screen offers it only when they are unreadable. */
    fun resetRules() = viewModelScope.launch {
        container.ruleRepository.reset()
    }
}

@Composable
fun rememberConfigViewModel(container: AppContainer): ConfigViewModel {
    return remember(container) { ConfigViewModel(container) }
}
