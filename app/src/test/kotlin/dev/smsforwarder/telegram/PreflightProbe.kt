package dev.smsforwarder.telegram

import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.crypto.PayloadV1
import dev.smsforwarder.crypto.UrlBudget
import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramClient.Result
import dev.smsforwarder.telegram.TelegramClient.WebAppButton
import dev.smsforwarder.telegram.TelegramSender.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Pre-flight against the real Bot API with a THROWAWAY test bot and test key
 * (Specification §4 step 5, §7, §11, §12.4). It drives
 * the production classes end to end: [MessageFormatter] →
 * [EncryptedMessageBuilder] → [TelegramSender] → [TelegramClient]; the owner
 * then opens the messages in the published Mini App on their phone.
 *
 * Opt-in only: it is skipped unless `SMSF_PREFLIGHT=1` is set, because the
 * test-bot file exists on the development machine and a normal test run must
 * never send anything. Once opted in, missing files fail instead of skipping.
 * Secrets are read from `~/.config/smsforwarder/` at test time, never through
 * a Gradle property, so they aren't task inputs:
 * `testbot.env` (`TG_TOKEN=…`), `testkey` (64 hex digits), `miniapp-url`.
 *
 * Output: only the key ID, part counts, URL lengths and outcomes. Never the
 * token, the key, the chat or any plaintext.
 *
 * ```
 * SMSF_PREFLIGHT=1 ./gradlew :app:testDebugUnitTest \
 *   --tests 'dev.smsforwarder.telegram.PreflightProbe' --rerun --no-build-cache
 * ```
 */
class PreflightProbe {

    private lateinit var token: String
    private lateinit var key: EncryptionKey
    private lateinit var url: MiniAppUrl

    private val client = TelegramClient()
    private val sender = TelegramSender(client::sendEncrypted, client::sendFailureNotice)

    @Before
    fun setUp() {
        assumeTrue("set SMSF_PREFLIGHT=1 to run the pre-flight", System.getenv("SMSF_PREFLIGHT") == "1")
        val dir = File(System.getProperty("user.home"), ".config/smsforwarder")
        token = File(dir, "testbot.env").readLines()
            .firstOrNull { it.startsWith("TG_TOKEN=") }?.removePrefix("TG_TOKEN=")?.trim()
            ?: error("testbot.env has no TG_TOKEN line")
        check(BotToken.isValidFormat(token)) { "TG_TOKEN format looks wrong" }
        key = EncryptionKey.parse(File(dir, "testkey").readText()) ?: error("testkey is not a valid key")
        url = when (val v = MiniAppUrl.validate(File(dir, "miniapp-url").readText().trim())) {
            is MiniAppUrl.Validation.Valid -> v.url
            is MiniAppUrl.Validation.Invalid -> error("miniapp-url is invalid: ${v.reason}")
        }
    }

    @Test
    fun preflight() = runBlocking {
        val budget = UrlBudget.partBudget(url.value)
        report("key ID ${key.id}; Mini App URL ${url.value.length} chars; part budget $budget B")

        // §4 step 3: the owner's private chat, as Detect chat finds it.
        val chatId = when (val r = client.findLatestPrivateChat(token)) {
            is Result.Ok -> r.value?.id ?: error("no private chat: send /start to the test bot, then re-run")
            else -> error("getUpdates failed: ${r.javaClass.simpleName}")
        }
        report("chat found")

        // a. §4 step 5: the full-size test message, three full parts, the longest URLs.
        val now = System.currentTimeMillis()
        val testButtons = EncryptedMessageBuilder.build(MessageFormatter.testParts(now, budget), key, url)
        assertEquals(3, testButtons.size)
        assertTrue(testButtons.all { it.url.length <= UrlBudget.MAX_BUTTON_URL_LENGTH })
        val a = sender.sendEncrypted(token, chatId, EncryptedKind.TEST, testButtons)
        report("a. test message: ${describe(testButtons)} → ${describe(a)}")
        assertEquals(Outcome.Sent, a)
        pause()

        // b1. A realistic short SMS: one part, a "Read" button.
        val shortBody = "Votre code de vérification est 482913. Ne le partagez avec personne. " +
            "Détails : https://example.com/verify?id=a1b2&x=1 — Ευχαριστούμε! 日本語テキスト 🙏🏽"
        val shortButtons = EncryptedMessageBuilder.build(
            MessageFormatter.smsParts("+1 555-0100", shortBody, System.currentTimeMillis(), budget), key, url,
        )
        assertEquals(listOf("Read"), shortButtons.map { it.text })
        val b1 = sender.sendEncrypted(token, chatId, EncryptedKind.SMS, shortButtons)
        report("b1. short SMS: ${describe(shortButtons)} → ${describe(b1)}")
        assertEquals(Outcome.Sent, b1)
        pause()

        // b2. A long multibyte SMS (~3 KB of UTF-8): two parts, split at code points (§12.4).
        val longBody = (1..40).joinToString(" ") { i -> "[$i] Ελληνικά και 日本語の長いメッセージ — émoji 🎉;" }
        val longButtons = EncryptedMessageBuilder.build(
            MessageFormatter.smsParts("MyBank", longBody, System.currentTimeMillis(), budget), key, url,
        )
        assertEquals(listOf("Part 1", "Part 2"), longButtons.map { it.text })
        val b2 = sender.sendEncrypted(token, chatId, EncryptedKind.SMS, longButtons)
        report("b2. long SMS (${longBody.toByteArray().size} B body): ${describe(longButtons)} → ${describe(b2)}")
        assertEquals(Outcome.Sent, b2)
        pause()

        // c. §7: a message Telegram rejects with a 400, built in test code only. Three
        // ~3,600-char URLs push the reply markup over Telegram's ~10 KB limit (§11),
        // so the sender must send exactly one failure notice.
        val bigBudget = UrlBudget.partBudget(url.value.length, maxButtonUrlLength = 3_600)
        val filler = "Pre-flight rejection probe. ".repeat(bigBudget).take(bigBudget - 1).toByteArray()
        val rejectButtons = (1..3).map { part ->
            WebAppButton("Part $part", url.value + "#m=" + PayloadV1.seal(key, part, 3, filler, bigBudget))
        }
        val c = sender.sendEncrypted(token, chatId, EncryptedKind.TEST, rejectButtons)
        report("c. oversized markup: ${describe(rejectButtons)} → ${describe(c)}")
        assertTrue("expected a rejection", c is Outcome.Rejected)
        assertTrue("the failure notice must go out", (c as Outcome.Rejected).noticeSent)
    }

    private fun describe(buttons: List<WebAppButton>): String =
        "${buttons.size} part(s) ${buttons.map { it.text }}, URL lengths ${buttons.map { it.url.length }}"

    private fun describe(outcome: Outcome): String = when (outcome) {
        Outcome.Sent -> "Sent"
        is Outcome.Failed -> "Failed(${outcome.error})"
        is Outcome.Rejected -> "Rejected(${outcome.rejection.description}); notice ${
            if (outcome.noticeSent) "sent" else "failed: ${outcome.notice}"
        }"
    }

    private fun report(line: String) = println("PREFLIGHT $line")

    /** At least 1 s between sends (Telegram's per-chat rate). */
    private fun pause() = Thread.sleep(1_500)
}
