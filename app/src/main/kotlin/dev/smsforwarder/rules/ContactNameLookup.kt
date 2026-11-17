package dev.smsforwarder.rules

/**
 * Resolves the contact display name for an SMS sender, for the `senderName`
 * predicate (Specification §5.3). Returns null when contacts are unavailable or
 * nothing matches; the predicate then evaluates to false.
 *
 * The Android implementation is `contacts.ContactsResolver`; tests use a fake.
 */
fun interface ContactNameLookup {
    suspend fun displayNameFor(from: String): String?
}
