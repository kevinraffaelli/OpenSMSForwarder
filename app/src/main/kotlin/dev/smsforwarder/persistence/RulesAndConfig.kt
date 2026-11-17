package dev.smsforwarder.persistence

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.decodeRules
import dev.smsforwarder.domain.encodeRules
import dev.smsforwarder.telegram.BotToken
import dev.smsforwarder.telegram.MiniAppUrl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Keys for the rules & config store (Specification §8). */
private object Keys {
    val Rules = stringPreferencesKey("rules_json")
    val ForwardingEnabled = booleanPreferencesKey("forwarding_enabled")
    val TelegramToken = stringPreferencesKey("telegram_token")
    val TelegramChatId = longPreferencesKey("telegram_chat_id")
    val TelegramChatLabel = stringPreferencesKey("telegram_chat_label")
    val Theme = stringPreferencesKey("theme")

    /** 64 lowercase hex digits, [EncryptionKey.hex] (Specification §12.1). */
    val EncryptionKeyHex = stringPreferencesKey("encryption_key")

    /** [MiniAppUrl.value] (Specification §13.6). */
    val MiniAppUrlValue = stringPreferencesKey("miniapp_url")
}

/** The stored rule list as read from disk (Specification §8). */
sealed interface RulesState {
    data class Loaded(val rules: List<Rule>) : RulesState

    /** The stored JSON couldn't be decoded. Nothing matches until it is reset. */
    data object Unreadable : RulesState
}

/**
 * The rules store (Specification §8): the whole list as one JSON string under
 * `rules_json`. Rules and config are two DataStore files because the rules are
 * one large JSON value and the config keys are small primitives.
 *
 * [store] is the `rules` Preferences DataStore; `di/AppContainer` creates it from
 * a Context, tests from a temporary file.
 */
class RuleRepository(private val store: DataStore<Preferences>) {

    val state: Flow<RulesState> = store.data.map { decode(it) }

    /**
     * Atomically replaces the list with `transform(current)` inside one
     * DataStore edit, so concurrent updates are never lost.
     *
     * @return false, writing nothing, when the stored rules are unreadable:
     *   only [reset] may overwrite them.
     */
    suspend fun update(transform: (List<Rule>) -> List<Rule>): Boolean {
        var applied = false
        store.edit { p ->
            val current = decode(p)
            if (current is RulesState.Loaded) {
                p[Keys.Rules] = encodeRules(transform(current.rules))
                applied = true
            }
        }
        return applied
    }

    /** Deletes every stored rule, including unreadable data. */
    suspend fun reset() {
        store.edit { it.remove(Keys.Rules) }
    }

    /** The rules to evaluate an SMS against; none when unreadable (fail closed). */
    suspend fun currentForEvaluation(): List<Rule> =
        when (val s = state.first()) {
            is RulesState.Loaded -> s.rules
            RulesState.Unreadable -> emptyList()
        }

    private fun decode(p: Preferences): RulesState {
        val raw = p[Keys.Rules] ?: return RulesState.Loaded(emptyList())
        return try {
            RulesState.Loaded(decodeRules(raw))
        } catch (_: IllegalArgumentException) {
            // SerializationException is an IllegalArgumentException, and so is
            // Rule's own init check. No logging: the JSON may hold rule text.
            RulesState.Unreadable
        }
    }
}

/** A setup item the forwarding gate needs (Specification §6 step 2). */
enum class ConfigItem { TOKEN, CHAT, KEY, MINIAPP_URL }

/**
 * The Config screen's theme (Specification §8, UI prefs), stored under `theme`
 * as [value]. Anything unknown, or nothing stored, means [SYSTEM].
 */
enum class ThemeMode(val value: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun parse(stored: String?): ThemeMode = entries.firstOrNull { it.value == stored } ?: SYSTEM
    }
}

/** Whether the stored setup allows encrypted forwarding (Specification §6 step 2, §12.1). */
sealed interface Readiness {

    /** Everything is present and valid. Not a data class: [toString] must not show the token. */
    class Ready(
        val token: String,
        val chatId: Long,
        val key: EncryptionKey,
        val miniAppUrl: MiniAppUrl,
    ) : Readiness {
        override fun toString(): String = "Ready(chatId=$chatId, key=$key, miniAppUrl=$miniAppUrl)"
    }

    /** [missing] lists every item that is missing or invalid; never empty. */
    data class NotReady(val missing: Set<ConfigItem>) : Readiness
}

/**
 * The config store (Specification §8): small primitive keys.
 *
 * [store] is the `config` Preferences DataStore; `di/AppContainer` creates it
 * from a Context, tests from a temporary file. The encryption key never leaves
 * this class except inside [Readiness.Ready]: the UI flows expose only its ID.
 */
class ConfigRepository(private val store: DataStore<Preferences>) {

    /**
     * The stored **Forward SMS** switch. It may be true while setup is
     * incomplete (left over from the plain-text era): the receiver checks
     * [readyToForward], not this flow.
     */
    val forwardingEnabled: Flow<Boolean> =
        store.data.map { it[Keys.ForwardingEnabled] ?: false }

    /**
     * The stored bot token (Specification §3), for requests only. There is no
     * flow of it: the token field is write-only (§12.1), so the UI never reads
     * it back. Kept out of backups (§8).
     */
    suspend fun telegramToken(): String = store.data.first()[Keys.TelegramToken].orEmpty()

    /** The owner's private chat with the bot; null until detected (§4). */
    val telegramChatId: Flow<Long?> =
        store.data.map { it[Keys.TelegramChatId] }

    /** Display name of that chat, for the UI only. */
    val telegramChatLabel: Flow<String> =
        store.data.map { it[Keys.TelegramChatLabel] ?: "" }

    /** The stored key's ID (Specification §12.1); null when missing or unreadable. Never the key. */
    val encryptionKeyId: Flow<String?> =
        store.data.map { p -> p[Keys.EncryptionKeyHex]?.let { EncryptionKey.parse(it)?.id } }

    /** The stored Mini App URL as saved (Specification §13.6); null until set. */
    val miniAppUrl: Flow<String?> =
        store.data.map { it[Keys.MiniAppUrlValue] }

    val theme: Flow<ThemeMode> =
        store.data.map { ThemeMode.parse(it[Keys.Theme]) }

    /**
     * The setup items that are missing or invalid (Specification §6 step 2),
     * empty when ready. For the UI: it carries neither the token nor the key.
     */
    val missingItems: Flow<Set<ConfigItem>> =
        store.data.map { p ->
            when (val r = readinessOf(p)) {
                is Readiness.Ready -> emptySet()
                is Readiness.NotReady -> r.missing
            }
        }

    /** One snapshot of the setup items the gate needs (Specification §6 step 2). */
    suspend fun readiness(): Readiness = readinessOf(store.data.first())

    /**
     * The receiver gate (Specification §6 step 2, §12.1 "Fail closed"): Ready
     * only when **Forward SMS** is on and the whole setup is valid, read from
     * one snapshot; null means drop the SMS.
     */
    suspend fun readyToForward(): Readiness.Ready? {
        val p = store.data.first()
        if (p[Keys.ForwardingEnabled] != true) return null
        return readinessOf(p) as? Readiness.Ready
    }

    /**
     * Turning forwarding on is refused unless the setup is Ready (Specification
     * §12.1 "Fail closed"), checked inside the same edit; turning it off always
     * succeeds.
     *
     * @return false, writing nothing, when turning on was refused.
     */
    suspend fun setForwardingEnabled(value: Boolean): Boolean {
        var applied = false
        store.edit { p ->
            if (!value || readinessOf(p) is Readiness.Ready) {
                p[Keys.ForwardingEnabled] = value
                applied = true
            }
        }
        return applied
    }

    suspend fun setTelegramToken(value: String) =
        store.edit { p -> p[Keys.TelegramToken] = value.trim() }

    suspend fun setTelegramChat(id: Long, label: String) =
        store.edit { p ->
            p[Keys.TelegramChatId] = id
            p[Keys.TelegramChatLabel] = label
        }

    /** Stores the key as 64 lowercase hex digits (Specification §12.1). */
    suspend fun setEncryptionKey(key: EncryptionKey) =
        store.edit { p -> p[Keys.EncryptionKeyHex] = key.hex }

    /**
     * Removes the key and turns **Forward SMS** off in one edit (Specification
     * §12.1 "Changing the key"). A key saved afterwards therefore never
     * restarts forwarding by itself: the owner turns the switch on again.
     */
    suspend fun removeEncryptionKey() =
        store.edit { p ->
            p.remove(Keys.EncryptionKeyHex)
            p[Keys.ForwardingEnabled] = false
        }

    suspend fun setMiniAppUrl(url: MiniAppUrl) =
        store.edit { p -> p[Keys.MiniAppUrlValue] = url.value }

    suspend fun setTheme(value: ThemeMode) =
        store.edit { p -> p[Keys.Theme] = value.value }

    /** Re-validates every stored item: §6 step 2 drops on "missing or invalid". */
    private fun readinessOf(p: Preferences): Readiness {
        val missing = mutableSetOf<ConfigItem>()
        val token = p[Keys.TelegramToken].orEmpty()
        if (!BotToken.isValidFormat(token)) missing += ConfigItem.TOKEN
        val chatId = p[Keys.TelegramChatId]
        if (chatId == null) missing += ConfigItem.CHAT
        val key = p[Keys.EncryptionKeyHex]?.let { EncryptionKey.parse(it) }
        if (key == null) missing += ConfigItem.KEY
        val url = p[Keys.MiniAppUrlValue]?.let { (MiniAppUrl.validate(it) as? MiniAppUrl.Validation.Valid)?.url }
        if (url == null) missing += ConfigItem.MINIAPP_URL
        return if (chatId != null && key != null && url != null && missing.isEmpty()) {
            Readiness.Ready(token, chatId, key, url)
        } else {
            Readiness.NotReady(missing)
        }
    }
}
