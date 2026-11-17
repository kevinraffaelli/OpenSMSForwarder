package dev.smsforwarder.telegram

/** The bot token format check (Specification §3), shared by [TelegramClient] and the config gate (§6). */
object BotToken {
    /** `<bot id>:<secret>` as issued by @BotFather; also keeps the request URL path safe. */
    private val FORMAT = Regex("^[0-9]+:[A-Za-z0-9_-]+$")

    fun isValidFormat(token: String): Boolean = FORMAT.matches(token)
}
