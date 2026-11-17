package dev.smsforwarder.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Key input, storage form and key ID (Specification §12.1). */
class EncryptionKeyTest {

    @Test
    fun validInputs_normalizeToLowercaseHex() {
        assertTrue(CryptoVectors.validKeys.isNotEmpty())
        for (case in CryptoVectors.validKeys) {
            val key = EncryptionKey.parse(case.input)
            assertNotNull(case.name, key)
            assertTrue("${case.name}: wrong hex", key!!.hex == case.hex)
        }
    }

    @Test
    fun invalidInputs_areRejected() {
        assertTrue(CryptoVectors.invalidKeys.isNotEmpty())
        for (case in CryptoVectors.invalidKeys) {
            assertNull(case.name, case.hex)
            assertNull(case.name, EncryptionKey.parse(case.input))
        }
    }

    @Test
    fun keyIds_matchTheAnchors() {
        assertEquals("66687aad", CryptoVectors.key("k0").id)
        assertEquals("630dcd29", CryptoVectors.key("k1").id)
        for ((name, id) in CryptoVectors.keyIds) {
            assertEquals(name, id, CryptoVectors.key(name).id)
        }
    }

    @Test
    fun nonAsciiDigitsAndWhitespace_areRejected() {
        val k1 = CryptoVectors.keys.getValue("k1")
        // Arabic-Indic zero, fullwidth 'a', em space separator, no-break space.
        for (bad in listOf("٠", "ａ")) {
            assertNull(EncryptionKey.parse(bad + k1.substring(1)))
        }
        assertNull(EncryptionKey.parse(k1.substring(0, 32) + " " + k1.substring(32)))
        assertNull(EncryptionKey.parse(k1.substring(0, 32) + " " + k1.substring(32)))
    }

    @Test
    fun toString_isRedacted() {
        val key = CryptoVectors.key("k1")
        val text = key.toString()
        assertEquals("EncryptionKey(id=630dcd29)", text)
        assertFalse(text.contains(key.hex))
        assertFalse(Regex("[0-9a-fA-F]{16,}").containsMatchIn(text))
        assertFalse("$key".contains(key.hex))
    }

    @Test
    fun idBytes_isADefensiveCopy() {
        val key = CryptoVectors.key("k1")
        key.idBytes.fill(0)
        assertEquals("630dcd29", key.idBytes.toHex())
    }
}
