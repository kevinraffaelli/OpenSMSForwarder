package dev.smsforwarder.crypto

import java.security.SecureRandom

/**
 * Supplies the 12-byte GCM nonce for each part (Specification §12.2).
 * Production uses [SecureRandomNonceSource]; tests inject fixed nonces to
 * reproduce the shared test vectors (Specification §12.5).
 */
fun interface NonceSource {
    fun next(): ByteArray
}

/** A fresh random nonce for every part (Specification §12.2). */
object SecureRandomNonceSource : NonceSource {
    private val random = SecureRandom()

    override fun next(): ByteArray = ByteArray(PayloadV1.NONCE).also(random::nextBytes)
}
