package com.smssentry.data.util

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.util.LruCache
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves phone numbers to contact display names and photo URIs.
 * Uses an LRU cache to avoid repeated ContentResolver queries.
 */
@Singleton
class ContactResolver @Inject constructor(
    private val context: Context
) {
    data class ContactInfo(
        val displayName: String,
        val photoUri: String? = null,
        val contactId: Long? = null
    )

    // Sized for a full inbox: real phones have 1-2k threads, and a smaller cache means every
    // inbox reload repeats most PhoneLookup queries. ~100 bytes/entry.
    private val cache = LruCache<String, ContactInfo>(4000)

    /**
     * Resolve a phone number to a contact name and photo.
     * Returns ContactInfo with the original address as displayName if no contact found.
     */
    @Synchronized
    fun resolve(address: String): ContactInfo {
        if (address.isBlank()) return ContactInfo(displayName = "Unknown")

        val normalized = normalizeNumber(address)
        cache.get(normalized)?.let { return it }

        // Alphanumeric sender IDs (VM-HDFCBK, JD-AIRTEL) are never saved contacts
        val info = if (address.any { it.isLetter() }) ContactInfo(displayName = address)
                   else fromPhoneBook(address) ?: ContactInfo(displayName = formatNumber(address))
        cache.put(normalized, info)
        return info
    }

    /**
     * Get just the display name for a phone number.
     */
    fun getDisplayName(address: String): String = resolve(address).displayName

    /**
     * Whole phone book keyed by last 10 digits, loaded in ONE query. Per-number PhoneLookup
     * cost ~7ms each: 11.6s for a 1.7k-thread inbox on a Galaxy F41.
     * ponytail: last-10-digit match; PhoneLookup's fuzzier matching only runs if the bulk load fails.
     */
    private var phoneBook: Map<String, ContactInfo>? = null

    private fun fromPhoneBook(address: String): ContactInfo? {
        val book = phoneBook ?: loadPhoneBook()?.also { phoneBook = it } ?: return lookupContact(address)
        return book[phoneKey(address)]
    }

    private fun loadPhoneBook(): Map<String, ContactInfo>? = try {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ),
            null, null, null
        )?.use { c ->
            HashMap<String, ContactInfo>(c.count * 2).apply {
                while (c.moveToNext()) {
                    val number = c.getString(0) ?: continue
                    val key = phoneKey(number).takeIf { it.isNotEmpty() } ?: continue
                    putIfAbsent(key, ContactInfo(c.getString(1) ?: formatNumber(number), c.getString(2), c.getLong(3)))
                }
            }
        }
    } catch (e: SecurityException) {
        null // READ_CONTACTS not granted
    }

    private fun phoneKey(number: String): String = number.filter(Char::isDigit).takeLast(10)

    private fun lookupContact(address: String): ContactInfo? {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(address)
        )
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    ContactsContract.PhoneLookup.DISPLAY_NAME,
                    ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI,
                    ContactsContract.PhoneLookup._ID
                ),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContactInfo(
                        displayName = cursor.getString(0) ?: formatNumber(address),
                        photoUri = cursor.getString(1),
                        contactId = cursor.getLong(2)
                    )
                } else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun normalizeNumber(number: String): String {
        return PhoneNumberUtils.normalizeNumber(number) ?: number
    }

    private fun formatNumber(number: String): String = formatForDisplay(number)

    /**
     * For bulk list loading: saved-contact name or the raw address, never formatted
     * (formatting costs ~1.8ms per number; callers format only what is visible).
     */
    @Synchronized
    fun resolveForList(address: String): ContactInfo {
        if (address.isBlank()) return ContactInfo(displayName = "Unknown")
        if (address.any { it.isLetter() }) return ContactInfo(displayName = address)
        return fromPhoneBook(address) ?: ContactInfo(displayName = address)
    }

    companion object {
        /** Formats a phone number for display; names and sender IDs pass through unchanged. */
        fun formatForDisplay(text: String): String =
            if (text.any { it.isLetter() }) text
            else PhoneNumberUtils.formatNumber(text, java.util.Locale.getDefault().country) ?: text
    }

    fun clearCache() {
        cache.evictAll()
        phoneBook = null
    }
}
