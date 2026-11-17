package dev.smsforwarder.telegram

import dev.smsforwarder.telegram.TelegramClient.EncryptedKind
import dev.smsforwarder.telegram.TelegramClient.WebAppButton
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TelegramClientTest {

    private val token = "123456789:AAH-test_token"
    private val ok = """{"ok":true,"result":{"message_id":7}}"""
    private val oneButton = listOf(WebAppButton("Read", "https://example.com/sms/#m=AQID"))
    private lateinit var server: MockWebServer
    private lateinit var client: TelegramClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = TelegramClient(baseUrl = server.url("/").toString().removeSuffix("/"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun reply(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    /** The request body as JSON; object equality ignores key order. */
    private fun takeJsonBody(path: String = "/bot$token/sendMessage") =
        server.takeRequest().let { request ->
            assertEquals("POST", request.method)
            assertEquals(path, request.path)
            Json.parseToJsonElement(request.body.readUtf8())
        }

    @Test
    fun sendEncrypted_sms_postsExactBody() {
        reply(200, ok)
        val buttons = listOf(
            WebAppButton("Part 1", "https://example.com/sms/#m=AQ"),
            WebAppButton("Part 2", "https://example.com/sms/#m=Ag"),
            WebAppButton("Part 3", "https://example.com/sms/#m=Aw"),
        )

        assertEquals(TelegramClient.Result.Ok(Unit), client.sendEncrypted(token, 42L, EncryptedKind.SMS, buttons))

        // Specification §3: fixed text, no parse_mode, one row of web_app buttons, previews off.
        val expected = Json.parseToJsonElement(
            """
            {"chat_id": 42,
             "text": "🔒 Encrypted SMS",
             "reply_markup": {"inline_keyboard": [[
               {"text": "Part 1", "web_app": {"url": "https://example.com/sms/#m=AQ"}},
               {"text": "Part 2", "web_app": {"url": "https://example.com/sms/#m=Ag"}},
               {"text": "Part 3", "web_app": {"url": "https://example.com/sms/#m=Aw"}}
             ]]},
             "link_preview_options": {"is_disabled": true}}
            """,
        )
        assertEquals(expected, takeJsonBody())
    }

    @Test
    fun sendEncrypted_test_postsExactBody() {
        reply(200, ok)

        client.sendEncrypted(token, 4503599627370495L, EncryptedKind.TEST, oneButton)

        val expected = Json.parseToJsonElement(
            """
            {"chat_id": 4503599627370495,
             "text": "🔒 Encrypted test message",
             "reply_markup": {"inline_keyboard": [[
               {"text": "Read", "web_app": {"url": "https://example.com/sms/#m=AQID"}}
             ]]},
             "link_preview_options": {"is_disabled": true}}
            """,
        )
        assertEquals(expected, takeJsonBody())
    }

    @Test
    fun sendFailureNotice_postsExactBody_withoutReplyMarkup() {
        reply(200, ok)

        assertEquals(TelegramClient.Result.Ok(Unit), client.sendFailureNotice(token, 42L))

        // Specification §7: the same body as an encrypted message, without reply_markup.
        val expected = Json.parseToJsonElement(
            """
            {"chat_id": 42,
             "text": "⚠️ An SMS arrived but couldn't be delivered (Telegram rejected the encrypted message).",
             "link_preview_options": {"is_disabled": true}}
            """,
        )
        assertEquals(expected, takeJsonBody())
    }

    @Test
    fun sendEncrypted_rejectsZeroOrMoreThanThreeButtons() {
        assertThrows(IllegalArgumentException::class.java) {
            client.sendEncrypted(token, 1, EncryptedKind.SMS, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.sendEncrypted(token, 1, EncryptedKind.SMS, List(4) { oneButton[0] })
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun errors_areClassified() {
        reply(401, """{"ok":false,"error_code":401,"description":"Unauthorized"}""")
        reply(403, """{"ok":false,"error_code":403,"description":"Forbidden: bot was blocked by the user"}""")
        reply(400, """{"ok":false,"error_code":400,"description":"Bad Request: BUTTON_URL_INVALID"}""")
        reply(429, """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":7}}""")
        reply(502, "<html>Bad Gateway</html>")
        reply(400, """{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}""")
        reply(404, """{"ok":false,"error_code":404,"description":"Not Found"}""")

        fun send() = client.sendEncrypted(token, 1, EncryptedKind.SMS, oneButton)
        assertEquals(TelegramClient.Result.Unauthorized("Unauthorized"), send())
        assertEquals(TelegramClient.Result.Forbidden("Forbidden: bot was blocked by the user"), send())
        assertEquals(TelegramClient.Result.BadRequest("Bad Request: BUTTON_URL_INVALID"), send())
        assertEquals(TelegramClient.Result.RetryAfter(7), send())
        assertEquals(TelegramClient.Result.NetworkError("HTTP 502"), send())
        assertEquals(
            TelegramClient.Result.BadRequest("Bad Request: chat not found"),
            client.sendFailureNotice(token, 1),
        )
        assertEquals(TelegramClient.Result.Unauthorized("Not Found"), client.getMe(token))
    }

    @Test
    fun unreachableServer_isNetworkError_withoutLeakingToken() {
        server.shutdown()

        for (result in listOf(
            client.sendEncrypted(token, 1, EncryptedKind.SMS, oneButton),
            client.sendFailureNotice(token, 1),
        )) {
            assertTrue(result is TelegramClient.Result.NetworkError)
            assertFalse((result as TelegramClient.Result.NetworkError).description.contains(token))
        }
    }

    /**
     * Specification §7: anything the HTTP stack throws is a failed call, never a
     * crash. A `file:` URL gives a connection that isn't an HttpURLConnection, so
     * the cast throws a ClassCastException before any request.
     */
    @Test
    fun unexpectedException_isNetworkError_withoutLeakingToken() {
        val broken = TelegramClient(baseUrl = "file:///nonexistent")

        for (result in listOf(
            broken.sendEncrypted(token, 1, EncryptedKind.SMS, oneButton),
            broken.sendFailureNotice(token, 1),
            broken.getMe(token),
            broken.findLatestPrivateChat(token),
        )) {
            assertTrue(result is TelegramClient.Result.NetworkError)
            assertFalse((result as TelegramClient.Result.NetworkError).description.contains(token))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun malformedToken_isRejectedWithoutARequest() {
        val bad = "123:abc/../getUpdates?x="

        for (result in listOf(
            client.sendEncrypted(bad, 1, EncryptedKind.SMS, oneButton),
            client.sendFailureNotice(bad, 1),
            client.getMe(bad),
            client.findLatestPrivateChat(bad),
        )) {
            assertTrue(result is TelegramClient.Result.Unauthorized)
            assertFalse((result as TelegramClient.Result.Unauthorized).description.contains(bad))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun getMe_returnsBotUsername() {
        reply(200, """{"ok":true,"result":{"id":1,"is_bot":true,"first_name":"Fwd","username":"my_fwd_bot"}}""")

        assertEquals(TelegramClient.Result.Ok(TelegramClient.Bot("my_fwd_bot")), client.getMe(token))
        assertEquals("/bot$token/getMe", server.takeRequest().path)
    }

    @Test
    fun findLatestPrivateChat_picksNewestPrivateChat() {
        reply(
            200,
            """
            {"ok":true,"result":[
              {"update_id":1,"message":{"message_id":1,"chat":{"id":111,"type":"private","first_name":"Old"},"text":"/start"}},
              {"update_id":2,"message":{"message_id":2,"chat":{"id":4503599627370495,"type":"private","first_name":"Ann","last_name":"Lee","username":"ann"},"text":"/start"}},
              {"update_id":3,"message":{"message_id":3,"chat":{"id":-100123,"type":"group","title":"Some group"},"text":"hi"}},
              {"update_id":4,"edited_message":{"message_id":2,"chat":{"id":999,"type":"private","first_name":"Edit"}}}
            ]}
            """.trimIndent(),
        )

        val result = client.findLatestPrivateChat(token)

        assertEquals(TelegramClient.Result.Ok(TelegramClient.Chat(4503599627370495L, "Ann Lee @ann")), result)
    }

    @Test
    fun findLatestPrivateChat_withoutMessages_returnsNull() {
        reply(200, """{"ok":true,"result":[]}""")

        val result = client.findLatestPrivateChat(token)

        assertTrue(result is TelegramClient.Result.Ok)
        assertNull((result as TelegramClient.Result.Ok).value)
    }
}
