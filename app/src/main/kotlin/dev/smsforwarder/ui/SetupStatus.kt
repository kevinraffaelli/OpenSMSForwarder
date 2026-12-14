package dev.smsforwarder.ui

import dev.smsforwarder.persistence.ConfigItem
import dev.smsforwarder.telegram.MiniAppUrl

// Pure helpers behind the Config screens: no android.* or Compose imports, so
// they are host-tested (SetupStatusTest).

/**
 * What the status card shows (Specification §6 step 2, §8, §12.1 "Fail closed").
 * [missing] is in [SetupText.ordered] order and never empty.
 */
sealed interface ForwardingStatus {
    /** Setup incomplete, **Forward SMS** off. */
    data class NotSetUp(val missing: List<ConfigItem>) : ForwardingStatus

    /** **Forward SMS** stored as on, but setup is incomplete: nothing is forwarded. */
    data class Blocked(val missing: List<ConfigItem>) : ForwardingStatus

    /** Ready, switched off. */
    data object Paused : ForwardingStatus

    /** Ready and switched on: the receiver forwards. */
    data object Forwarding : ForwardingStatus

    val switchOn: Boolean get() = this is Blocked || this is Forwarding

    /**
     * The switch can be turned on only when ready (the repository refuses it
     * otherwise too); a blocked switch can still be turned off.
     */
    val switchEnabled: Boolean get() = this !is NotSetUp

    companion object {
        fun of(storedOn: Boolean, missing: Set<ConfigItem>): ForwardingStatus = when {
            missing.isEmpty() -> if (storedOn) Forwarding else Paused
            storedOn -> Blocked(SetupText.ordered(missing))
            else -> NotSetUp(SetupText.ordered(missing))
        }
    }
}

/**
 * State of the one-time on-site setup that lets the phone run unattended
 * (Specification §9). Computed by [ConfigActivity] on every resume.
 */
data class SetupChecklist(
    val smsPermission: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    /** "Pause app activity if unused" is off; null when the device has no such setting. */
    val unusedAppRestrictionsOff: Boolean? = null,
    /** Android 15+ blocks SMS permissions for sideloaded apps until "Allow restricted settings". */
    val showRestrictedSettingsHint: Boolean = false,
    /** READ_CONTACTS, needed only by senderName conditions (Specification §5.3, §9). */
    val contactsPermission: Boolean = false,
    /**
     * Notification access is granted, so messages are also read from the
     * messaging app's and WhatsApp's notifications (Specification §14.5).
     * Optional: it doesn't count for [landingScreen].
     */
    val notificationAccess: Boolean = false,
    /**
     * Android 15+ hides one-time codes from notification listeners unless the
     * app-op `RECEIVE_SENSITIVE_NOTIFICATIONS` is allowed (Specification
     * §14.5). Null when the phone has no such rule or it can't be read.
     */
    val sensitiveNotificationsAllowed: Boolean? = null,
)

/** The Config Activity's two screens, one per tab of the bottom bar (Specification §2). */
enum class Screen { SETUP, RULES }

/**
 * The screen a launch opens on (Specification §2): **Rules** once setup is
 * complete, **Setup** otherwise. Complete means nothing in [missing] and the
 * three §9 items the app can check itself. The §9 reminders (items 4–8), the
 * contacts permission and the **Forward SMS** switch don't count.
 */
fun landingScreen(missing: Set<ConfigItem>, checklist: SetupChecklist): Screen {
    val checklistDone = checklist.smsPermission &&
        checklist.batteryUnrestricted &&
        checklist.unusedAppRestrictionsOff != false // null: nothing to switch off
    return if (missing.isEmpty() && checklistDone) Screen.RULES else Screen.SETUP
}

/** The Config screens' wording for setup items and validation errors. */
object SetupText {

    /** Specification §4's order: token, chat, Mini App URL, key. */
    private val ORDER = listOf(ConfigItem.TOKEN, ConfigItem.CHAT, ConfigItem.MINIAPP_URL, ConfigItem.KEY)

    fun ordered(items: Set<ConfigItem>): List<ConfigItem> = ORDER.filter { it in items }

    fun describe(item: ConfigItem): String = when (item) {
        ConfigItem.TOKEN -> "bot token"
        ConfigItem.CHAT -> "chat"
        ConfigItem.MINIAPP_URL -> "Mini App URL"
        ConfigItem.KEY -> "encryption key"
    }

    fun describeMissing(items: Collection<ConfigItem>): String =
        ORDER.filter { it in items }.joinToString { describe(it) }

    /** Why a typed Mini App URL was refused (Specification §13.6). */
    fun describe(reason: MiniAppUrl.Reason): String = when (reason) {
        MiniAppUrl.Reason.EMPTY -> "Enter the Mini App URL."
        MiniAppUrl.Reason.TOO_LONG -> "The URL is too long (at most ${MiniAppUrl.MAX_LENGTH} characters)."
        MiniAppUrl.Reason.NOT_HTTPS -> "The URL must start with https:// (lowercase)."
        MiniAppUrl.Reason.FRAGMENT -> "The URL can't contain #."
        MiniAppUrl.Reason.BAD_CHARACTER ->
            "The URL contains a character that Telegram may encode (such as a space, a quote, | or a " +
                "non-ASCII letter). Use the plain address, with % only as %XX."
        MiniAppUrl.Reason.NO_HOST -> "The URL needs a host name after https://."
        MiniAppUrl.Reason.NO_PATH -> "The URL needs a path: add / after the host name."
    }

    /** Why a typed key was refused (Specification §12.1). Never echoes the input. */
    const val BAD_KEY = "Enter the key as 64 hex digits (0–9, a–f). Spaces and dashes are ignored."

    /** Why a typed bot token was refused before any request (Specification §3). */
    const val BAD_TOKEN = "That isn't a bot token. Copy the whole token from @BotFather (digits, a colon, then letters)."
}
