package dev.smsforwarder.sms

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.crypto.NonceSource
import dev.smsforwarder.crypto.ReferenceDecoder
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.Sms
import dev.smsforwarder.persistence.ConfigRepository
import dev.smsforwarder.persistence.RuleRepository
import dev.smsforwarder.rules.RuleEngine
import dev.smsforwarder.telegram.DeliveryStatus
import dev.smsforwarder.telegram.MiniAppUrl
import dev.smsforwarder.telegram.TelegramClient
import dev.smsforwarder.telegram.TelegramSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule as JUnitRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

/**
 * The whole forwarding pipeline (Specification §6) against MockWebServer:
 * real repositories, rule engine, formatter, builder, sender and client.
 * The canary: no part of the SMS ever appears in a request.
 */
class ForwarderTest {

    @get:JUnitRule
    val tmp = TemporaryFolder()

    private val token = "123456789:AAH-test_token"
    private val key = EncryptionKey.parse("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")!!
    private val url = (MiniAppUrl.validate("https://example.com/sms/") as MiniAppUrl.Validation.Valid).url

    private val canary = "CANARY-q7Zx"
    private val sender = "+15550001111"
    private val code = "918273"
    private val body = "$canary Your code is $code. Ünïcødé 😀"

    private lateinit var server: MockWebServer
    private var stores = 0

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newStore(scope: CoroutineScope): DataStore<Preferences> {
        val name = "store${stores++}.preferences_pb"
        return PreferenceDataStoreFactory.create(scope = scope, produceFile = { tmp.newFile(name).also { it.delete() } })
    }

    private class Setup(val forwarder: Forwarder, val config: ConfigRepository, val rules: RuleRepository, val status: DeliveryStatus)

    private suspend fun TestScope.setup(complete: Boolean = true, switchOn: Boolean = true): Setup {
        val config = ConfigRepository(newStore(backgroundScope))
        val rules = RuleRepository(newStore(backgroundScope))
        if (complete) {
            config.setTelegramToken(token)
            config.setTelegramChat(42L, "Owner")
            config.setEncryptionKey(key)
            config.setMiniAppUrl(url)
        }
        if (switchOn) config.setForwardingEnabled(true)
        rules.update {
            listOf(Rule("r1", "Codes", enabled = true, predicates = listOf(Predicate.ContainsKeyword("code"))))
        }
        val client = TelegramClient(baseUrl = server.url("/").toString().removeSuffix("/"))
        val status = DeliveryStatus()
        val forwarder = Forwarder(
            config = config,
            rules = rules,
            engine = RuleEngine(),
            contacts = { null },
            sender = TelegramSender(client::sendEncrypted, client::sendFailureNotice),
            status = status,
            // Fixed nonces keep the ciphertext, and so the canary check, deterministic.
            nonces = countingNonces(),
            zone = { ZoneOffset.UTC },
        )
        return Setup(forwarder, config, rules, status)
    }

    private fun countingNonces(): NonceSource {
        var n = 0
        return NonceSource { ByteArray(12) { i -> if (i == 11) (++n).toByte() else 0x33 } }
    }

    private fun reply(status: Int, json: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(json))
    }

    private fun takeRequests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()

    /** No piece of the SMS, in any form, in the path or the body. */
    private fun assertNoSmsContent(requests: List<RecordedRequest>, vararg extra: String) {
        for (r in requests) {
            val raw = r.path + "\n" + r.body.clone().readUtf8()
            for (secret in listOf(canary, sender, "15550001111", code, "Ünïcødé", "😀", "\\ud83d", "Your code") + extra) {
                assertFalse("request contains \"$secret\"", raw.contains(secret, ignoreCase = true))
            }
        }
    }

    private fun buttonsOf(request: RecordedRequest): List<JsonObject> {
        val json = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
        val rows = json["reply_markup"]!!.jsonObject["inline_keyboard"]!!.jsonArray
        assertEquals(1, rows.size)
        return rows[0].jsonArray.map { it.jsonObject }
    }

    private fun decryptAll(request: RecordedRequest): List<ReferenceDecoder.Result> =
        buttonsOf(request).map { b ->
            val buttonUrl = b["web_app"]!!.jsonObject["url"]!!.jsonPrimitive.content
            assertTrue(buttonUrl.startsWith("https://example.com/sms/#m="))
            ReferenceDecoder.decode(buttonUrl.substringAfter("#m="), key)
        }

    @Test
    fun matchingSms_isSentOnlyAsCiphertext() = runTest {
        val s = setup()
        reply(200, """{"ok":true,"result":{"message_id":1}}""")

        val outcome = s.forwarder.forward(Sms(sender, body, timestamp = 0L))

        assertEquals(TelegramSender.Outcome.Sent, outcome)
        assertTrue(s.status.last.value is DeliveryStatus.Last.Sent)
        val requests = takeRequests()
        assertEquals(1, requests.size)
        assertEquals("/bot$token/sendMessage", requests[0].path)
        assertNoSmsContent(requests)
        val json = Json.parseToJsonElement(requests[0].body.clone().readUtf8()).jsonObject
        assertEquals("🔒 Encrypted SMS", json["text"]!!.jsonPrimitive.content)
        // The content is in the ciphertext, and only there.
        assertEquals(
            listOf(ReferenceDecoder.Ok(1, 1, "SMS from $sender\n1970-01-01T00:00:00\n$body")),
            decryptAll(requests[0]),
        )
    }

    @Test
    fun longSms_isSplit_andStillNeverInARequest() = runTest {
        val s = setup()
        reply(200, """{"ok":true,"result":{"message_id":1}}""")
        val long = "$body " + "$canary-filler ".repeat(300)

        s.forwarder.forward(Sms(sender, long, timestamp = 0L))

        val requests = takeRequests()
        assertEquals(1, requests.size)
        assertNoSmsContent(requests, "filler")
        val decoded = decryptAll(requests[0]).map { it as ReferenceDecoder.Ok }
        assertEquals(3, decoded.size)
        assertEquals(listOf("Part 1", "Part 2", "Part 3"), buttonsOf(requests[0]).map { it["text"]!!.jsonPrimitive.content })
        assertTrue(decoded.all { it.parts == 3 && it.text.startsWith("SMS from $sender\n") })
    }

    @Test
    fun rejectedSms_sendsOneFailureNotice_withoutContent() = runTest {
        val s = setup()
        reply(400, """{"ok":false,"error_code":400,"description":"Bad Request: BUTTON_URL_INVALID"}""")
        reply(200, """{"ok":true,"result":{"message_id":2}}""")

        val outcome = s.forwarder.forward(Sms(sender, body, timestamp = 0L))

        assertTrue(outcome is TelegramSender.Outcome.Rejected && outcome.noticeSent)
        assertTrue(s.status.last.value is DeliveryStatus.Last.RejectedNoticeSent)
        val requests = takeRequests()
        assertEquals(2, requests.size)
        assertNoSmsContent(requests)
        val notice = Json.parseToJsonElement(requests[1].body.readUtf8()).jsonObject
        assertEquals(TelegramClient.FAILURE_NOTICE_TEXT, notice["text"]!!.jsonPrimitive.content)
        assertFalse(notice.containsKey("reply_markup"))
    }

    @Test
    fun nonMatchingSms_sendsNothing() = runTest {
        val s = setup()

        assertNull(s.forwarder.forward(Sms(sender, "$canary no keyword here", timestamp = 0L)))

        assertEquals(0, server.requestCount)
        assertEquals(DeliveryStatus.Last.None, s.status.last.value)
    }

    @Test
    fun switchOff_sendsNothing() = runTest {
        val s = setup(switchOn = false)

        assertNull(s.forwarder.forward(Sms(sender, body, timestamp = 0L)))

        assertEquals(0, server.requestCount)
    }

    @Test
    fun incompleteSetup_sendsNothing() = runTest {
        // Token and chat but no key or Mini App URL: the switch is refused, and the gate drops the SMS.
        val s = setup(complete = false)
        s.config.setTelegramToken(token)
        s.config.setTelegramChat(42L, "Owner")
        assertFalse(s.config.setForwardingEnabled(true))

        assertNull(s.forwarder.forward(Sms(sender, body, timestamp = 0L)))

        assertEquals(0, server.requestCount)
    }
}
