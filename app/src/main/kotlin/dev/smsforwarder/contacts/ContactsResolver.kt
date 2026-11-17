package dev.smsforwarder.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import dev.smsforwarder.rules.ContactNameLookup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Contacts lookup for the `senderName` predicate (Specification §5.3 and §9).
 *
 * Behavior of the predicate when contacts are unavailable:
 *  - No READ_CONTACTS permission granted, or no matching contact found,
 *    ⇒ predicate evaluates to **false** (the engine treats this as "no
 *    match"), **not** an error. Per §5.3 and AGENTS.md.
 */
class ContactsResolver(private val context: Context) : ContactNameLookup {

    private val resolver get() = context.applicationContext.contentResolver

    fun hasReadContacts(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Returns the display name (case-insensitive, trimmed comparison by
     * the engine) for [from], or null if not found or contacts unavailable.
     * Designed to be called on a worker thread (the SmsReceiver coroutine
     * per §9 / AGENTS.md decision).
     */
    override suspend fun displayNameFor(from: String): String? = withContext(Dispatchers.IO) {
        if (!hasReadContacts()) {
            return@withContext null
        }
        // The lookup needs digits; an alphanumeric sender ID can't be a contact.
        val normalized = digitsOnly(from)
        if (normalized.isEmpty()) {
            return@withContext null
        }
        runCatching { queryDisplayName(normalized) }.getOrNull()
    }

    private fun queryDisplayName(number: String): String? {
        val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon()
            .appendPath(number)
            .build()
        resolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return null
    }
}

// Digits-only for PhoneLookup; deliberately not RuleEngine.normalizeNumber,
// which keeps letters for alphanumeric sender IDs (Specification §5.3).
private fun digitsOnly(raw: String): String =
    raw.filter { it.isDigit() }
