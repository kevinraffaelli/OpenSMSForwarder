package dev.smsforwarder.persistence

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.smsforwarder.crypto.EncryptionKey
import dev.smsforwarder.telegram.MiniAppUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule as JUnitRule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Specification §6 step 2, §8, §12.1 "Fail closed", §13.6. */
class ConfigRepositoryTest {

    @get:JUnitRule
    val tmp = TemporaryFolder()

    // The stored names are the on-disk format (Specification §8).
    private val forwardingKey = booleanPreferencesKey("forwarding_enabled")
    private val keyKey = stringPreferencesKey("encryption_key")
    private val urlKey = stringPreferencesKey("miniapp_url")
    private val tokenKey = stringPreferencesKey("telegram_token")
    private val themeKey = stringPreferencesKey("theme")

    private val token = "123456789:AAH-test_token"
    private val keyHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val key = EncryptionKey.parse(keyHex)!!
    private val url = (MiniAppUrl.validate("https://example.com/sms/") as MiniAppUrl.Validation.Valid).url

    private var stores = 0

    // backgroundScope: the test's own scope would wait for the store's actor forever.
    // One file per store: DataStore allows only one active instance per file.
    private fun newStore(scope: CoroutineScope): DataStore<Preferences> {
        val name = "config${stores++}.preferences_pb"
        return PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { tmp.newFile(name).also { it.delete() } },
        )
    }

    private suspend fun ConfigRepository.completeSetup() {
        setTelegramToken(token)
        setTelegramChat(42L, "Owner")
        setEncryptionKey(key)
        setMiniAppUrl(url)
    }

    private fun TestScope.newRepo(): Pair<DataStore<Preferences>, ConfigRepository> {
        val store = newStore(backgroundScope)
        return store to ConfigRepository(store)
    }

    @Test
    fun roundTrips() = runTest {
        val (store, repo) = newRepo()
        repo.completeSetup()
        assertEquals(token, repo.telegramToken())
        assertEquals(42L, repo.telegramChatId.first())
        assertEquals("Owner", repo.telegramChatLabel.first())
        assertEquals(key.id, repo.encryptionKeyId.first())
        assertEquals("https://example.com/sms/", repo.miniAppUrl.first())
        // Stored forms (Specification §8, §12.1): 64 lowercase hex digits, the URL as validated.
        assertEquals(keyHex, store.data.first()[keyKey])
        assertEquals("https://example.com/sms/", store.data.first()[urlKey])
    }

    @Test
    fun uppercaseKeyInput_isStoredLowercase() = runTest {
        val (store, repo) = newRepo()
        repo.setEncryptionKey(EncryptionKey.parse(keyHex.uppercase())!!)
        assertEquals(keyHex, store.data.first()[keyKey])
    }

    @Test
    fun keyFlow_exposesOnlyTheId() = runTest {
        val (_, repo) = newRepo()
        assertNull(repo.encryptionKeyId.first())
        repo.setEncryptionKey(key)
        val id = repo.encryptionKeyId.first()
        assertEquals(key.id, id)
        assertEquals(8, id!!.length)
        assertNotEquals(keyHex, id)
    }

    @Test
    fun emptyStore_isNotReady_forEveryItem() = runTest {
        val (_, repo) = newRepo()
        assertEquals(Readiness.NotReady(ConfigItem.entries.toSet()), repo.readiness())
    }

    @Test
    fun completeSetup_isReady() = runTest {
        val (_, repo) = newRepo()
        repo.completeSetup()
        val ready = repo.readiness() as Readiness.Ready
        assertEquals(token, ready.token)
        assertEquals(42L, ready.chatId)
        assertEquals(key.id, ready.key.id)
        assertEquals(url, ready.miniAppUrl)
    }

    @Test
    fun ready_toString_redactsTokenAndKey() = runTest {
        val (_, repo) = newRepo()
        repo.completeSetup()
        val text = repo.readiness().toString()
        assertFalse(text, text.contains(token))
        assertFalse(text, text.contains("AAH-test_token"))
        assertFalse(text, text.contains(keyHex))
    }

    @Test
    fun eachMissingItem_isReported() = runTest {
        // Every subset of the four items: exactly the absent ones are reported.
        for (mask in 0 until 16) {
            val (_, repo) = newRepo()
            if (mask and 1 != 0) repo.setTelegramToken(token)
            if (mask and 2 != 0) repo.setTelegramChat(42L, "Owner")
            if (mask and 4 != 0) repo.setEncryptionKey(key)
            if (mask and 8 != 0) repo.setMiniAppUrl(url)
            val expected = buildSet {
                if (mask and 1 == 0) add(ConfigItem.TOKEN)
                if (mask and 2 == 0) add(ConfigItem.CHAT)
                if (mask and 4 == 0) add(ConfigItem.KEY)
                if (mask and 8 == 0) add(ConfigItem.MINIAPP_URL)
            }
            val r = repo.readiness()
            if (expected.isEmpty()) assertTrue("mask $mask", r is Readiness.Ready)
            else assertEquals("mask $mask", Readiness.NotReady(expected), r)
        }
    }

    @Test
    fun badTokenFormat_isNotReady() = runTest {
        for (bad in listOf("not-a-token", "123:abc def", "abc:def", ":secret", "123456789:", " ")) {
            val (_, repo) = newRepo()
            repo.completeSetup()
            repo.setTelegramToken(bad)
            assertEquals(bad, Readiness.NotReady(setOf(ConfigItem.TOKEN)), repo.readiness())
        }
    }

    @Test
    fun badStoredKey_isNotReady_andHasNoId() = runTest {
        for (bad in listOf("", "zz" + keyHex.drop(2), keyHex.dropLast(2), keyHex + "00", "not hex")) {
            val (store, repo) = newRepo()
            repo.completeSetup()
            store.edit { it[keyKey] = bad }
            assertEquals(bad, Readiness.NotReady(setOf(ConfigItem.KEY)), repo.readiness())
            assertNull(bad, repo.encryptionKeyId.first())
        }
    }

    @Test
    fun badStoredUrl_isNotReady() = runTest {
        for (bad in listOf("", "http://example.com/", "https://example.com", "https://example.com/#x", "https://e.com/a b")) {
            val (store, repo) = newRepo()
            repo.completeSetup()
            store.edit { it[urlKey] = bad }
            assertEquals(bad, Readiness.NotReady(setOf(ConfigItem.MINIAPP_URL)), repo.readiness())
        }
    }

    @Test
    fun switch_isRefusedUntilReady() = runTest {
        val (store, repo) = newRepo()
        assertFalse(repo.setForwardingEnabled(true))
        assertNull(store.data.first()[forwardingKey])
        assertFalse(repo.forwardingEnabled.first())

        repo.setTelegramToken(token)
        repo.setTelegramChat(42L, "Owner")
        repo.setEncryptionKey(key)
        assertFalse(repo.setForwardingEnabled(true)) // still no Mini App URL
        assertNull(store.data.first()[forwardingKey])

        repo.setMiniAppUrl(url)
        assertTrue(repo.setForwardingEnabled(true))
        assertTrue(repo.forwardingEnabled.first())
    }

    @Test
    fun switchOff_isAlwaysAllowed() = runTest {
        val (store, repo) = newRepo()
        store.edit { it[forwardingKey] = true } // left over, setup incomplete
        assertTrue(repo.setForwardingEnabled(false))
        assertFalse(repo.forwardingEnabled.first())
    }

    @Test
    fun readyToForward_needsSwitchOnAndReady() = runTest {
        val (store, repo) = newRepo()
        assertNull(repo.readyToForward())

        // A switch left on from the plain-text era, with only token and chat set.
        store.edit { it[forwardingKey] = true; it[tokenKey] = token }
        repo.setTelegramChat(42L, "Owner")
        assertNull(repo.readyToForward())

        repo.setEncryptionKey(key)
        repo.setMiniAppUrl(url)
        val ready = repo.readyToForward()
        assertEquals(token, ready?.token)
        assertEquals(42L, ready?.chatId)

        assertTrue(repo.setForwardingEnabled(false))
        assertNull(repo.readyToForward()) // ready, but switched off

        assertTrue(repo.setForwardingEnabled(true))
        store.edit { it[urlKey] = "https://example.com" } // stored URL turns invalid
        assertNull(repo.readyToForward())
    }

    @Test
    fun removeKey_deletesTheKeyAndSwitchesForwardingOff() = runTest {
        val (store, repo) = newRepo()
        repo.completeSetup()
        assertTrue(repo.setForwardingEnabled(true))
        assertEquals(key.id, repo.readyToForward()?.key?.id)

        repo.removeEncryptionKey()
        val stored = store.data.first()
        assertNull(stored[keyKey])
        assertEquals(false, stored[forwardingKey])
        assertNull(repo.encryptionKeyId.first())
        assertFalse(repo.forwardingEnabled.first())
        assertEquals(Readiness.NotReady(setOf(ConfigItem.KEY)), repo.readiness())
        assertNull(repo.readyToForward())
        // Nothing else is touched.
        assertEquals(token, repo.telegramToken())
        assertEquals(42L, repo.telegramChatId.first())
        assertEquals("https://example.com/sms/", repo.miniAppUrl.first())
    }

    @Test
    fun newKeyAfterRemove_leavesTheSwitchOff() = runTest {
        val (_, repo) = newRepo()
        repo.completeSetup()
        assertTrue(repo.setForwardingEnabled(true))
        repo.removeEncryptionKey()

        // Specification §12.1: a new key never restarts forwarding by itself.
        val other = EncryptionKey.parse("ff".repeat(32))!!
        repo.setEncryptionKey(other)
        assertTrue(repo.readiness() is Readiness.Ready)
        assertFalse(repo.forwardingEnabled.first())
        assertNull(repo.readyToForward())

        assertTrue(repo.setForwardingEnabled(true))
        assertEquals(other.id, repo.readyToForward()?.key?.id)
    }

    @Test
    fun removeKey_withoutAKey_onlySwitchesOff() = runTest {
        val (store, repo) = newRepo()
        store.edit { it[forwardingKey] = true } // left over, setup incomplete
        repo.removeEncryptionKey()
        assertFalse(repo.forwardingEnabled.first())
        assertEquals(Readiness.NotReady(ConfigItem.entries.toSet()), repo.readiness())
    }

    @Test
    fun missingItems_tracksReadiness_andIsEmptyWhenReady() = runTest {
        val (store, repo) = newRepo()
        assertEquals(ConfigItem.entries.toSet(), repo.missingItems.first())
        repo.setTelegramToken(token)
        repo.setTelegramChat(42L, "Owner")
        assertEquals(setOf(ConfigItem.KEY, ConfigItem.MINIAPP_URL), repo.missingItems.first())
        repo.setEncryptionKey(key)
        repo.setMiniAppUrl(url)
        assertEquals(emptySet<ConfigItem>(), repo.missingItems.first())
        store.edit { it[tokenKey] = "not-a-token" } // re-validated, like readiness()
        assertEquals(setOf(ConfigItem.TOKEN), repo.missingItems.first())
    }

    @Test
    fun theme_defaultsToSystem_andRoundTrips() = runTest {
        val (store, repo) = newRepo()
        assertEquals(ThemeMode.SYSTEM, repo.theme.first())
        for (mode in ThemeMode.entries) {
            repo.setTheme(mode)
            assertEquals(mode, repo.theme.first())
            assertEquals(mode.value, store.data.first()[themeKey])
        }
        store.edit { it[themeKey] = "sepia" } // unknown → system
        assertEquals(ThemeMode.SYSTEM, repo.theme.first())
    }

    @Test
    fun themeMode_parse() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse("system"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.parse("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.parse("dark"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse(""))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse("Dark")) // stored values are lowercase
    }
}
