package dev.smsforwarder.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `testvectors/crypto-v1.json` (Specification §12.5), loaded as a test
 * resource (app/build.gradle.kts adds testvectors/ to the test resources).
 */
object CryptoVectors {

    class KeyCase(val name: String, val input: String, val hex: String?)
    class Budget(val maxUrl: Int, val urlLength: Int, val budget: Int)
    class Valid(
        val name: String,
        val key: String,
        val nonceHex: String,
        val part: Int,
        val parts: Int,
        val budget: Int,
        val plaintext: String,
        val plaintextHex: String,
        val paddedLength: Int,
        val headerHex: String,
        val payload: String,
    )
    class Invalid(val name: String, val key: String, val payload: String, val error: String)

    private val root: JsonObject by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/crypto-v1.json")) {
            "crypto-v1.json not on the test classpath"
        }
        Json.parseToJsonElement(stream.use { it.readBytes().decodeToString() }).jsonObject
    }

    /** Key name (k0, k1) → hex. */
    val keys: Map<String, String> by lazy {
        root.obj("keys").mapValues { it.value.jsonObject.str("hex") }
    }

    /** Key name → expected key ID. */
    val keyIds: Map<String, String> by lazy {
        root.obj("keys").mapValues { it.value.jsonObject.str("id") }
    }

    val validKeys: List<KeyCase> by lazy { keyCases("valid") }
    val invalidKeys: List<KeyCase> by lazy { keyCases("invalid") }

    val budgets: List<Budget> by lazy {
        root.arr("budgets").map {
            val o = it.jsonObject
            Budget(o.int("L"), o.int("urlLength"), o.int("budget"))
        }
    }

    val valid: List<Valid> by lazy {
        root.arr("valid").map {
            val o = it.jsonObject
            Valid(
                name = o.str("name"),
                key = o.str("key"),
                nonceHex = o.str("nonceHex"),
                part = o.int("part"),
                parts = o.int("parts"),
                budget = o.int("budget"),
                plaintext = o.str("plaintext"),
                plaintextHex = o.str("plaintextHex"),
                paddedLength = o.int("paddedLength"),
                headerHex = o.str("headerHex"),
                payload = o.str("payload"),
            )
        }
    }

    val invalid: List<Invalid> by lazy {
        root.arr("invalid").map {
            val o = it.jsonObject
            Invalid(o.str("name"), o.str("key"), o.str("payload"), o.str("error"))
        }
    }

    val errorOrder: List<String> by lazy { root.arr("errorOrder").map { it.jsonPrimitive.content } }

    val errorMessages: Map<String, String> by lazy {
        root.obj("errorMessages").mapValues { it.value.jsonPrimitive.content }
    }

    fun key(name: String): EncryptionKey = checkNotNull(EncryptionKey.parse(keys.getValue(name)))

    private fun keyCases(group: String): List<KeyCase> =
        root.obj("keyParsing").arr(group).map {
            val o = it.jsonObject
            val hex = o.getValue("hex")
            KeyCase(o.str("name"), o.str("input"), if (hex is JsonNull) null else hex.jsonPrimitive.content)
        }

    private fun JsonObject.obj(name: String): JsonObject = getValue(name).jsonObject
    private fun JsonObject.arr(name: String): JsonArray = getValue(name).jsonArray
    private fun JsonObject.str(name: String): String = getValue(name).jsonPrimitive.content
    private fun JsonObject.int(name: String): Int = getValue(name).jsonPrimitive.int
}

fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0)
    return ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
