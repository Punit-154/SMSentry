package com.smssentry.mms

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.Telephony.Mms
import android.provider.Telephony.Threads
import android.util.Log
import com.smssentry.data.model.SmsMessage
import com.smssentry.mms.lib.pdu.CharacterSets
import com.smssentry.mms.lib.pdu.PduBody
import com.smssentry.mms.lib.pdu.PduHeaders
import com.smssentry.mms.lib.pdu.PduPart
import com.smssentry.mms.lib.pdu.RetrieveConf

/**
 * Reads and writes MMS in the system Telephony.Mms provider (we are the default SMS app,
 * so persisting is our job). Replaces AOSP's PduPersister, which depends on hidden APIs.
 */
object MmsStore {

    private const val TAG = "MmsStore"
    const val ID_PREFIX = "mms:"
    private val PART_URI: Uri = Uri.parse("content://mms/part")

    data class Incoming(val messageId: Long, val threadId: Long, val sender: String, val text: String)

    // ── Write ────────────────────────────────────────────────────────────

    /** Stores a downloaded MMS in the inbox. Returns null if the provider refused the insert. */
    fun persistInbox(context: Context, conf: RetrieveConf, subId: Int): Incoming? {
        val cr = context.contentResolver
        val from = conf.from?.string?.takeIf { it.isNotBlank() } ?: "Unknown"
        val to = conf.to.orEmpty().mapNotNull { it?.string }
        val cc = conf.cc.orEmpty().mapNotNull { it?.string }
        // ponytail: our own number is unknown (needs READ_PHONE_NUMBERS), so a group thread
        // is sender + every To/Cc address, which includes our own number. Filter it out
        // once the self number is available.
        val others = to + cc
        val threadAddresses = if (others.size > 1) (listOf(from) + others).toSet() else setOf(from)
        val threadId = Threads.getOrCreateThreadId(context, threadAddresses)

        val nowSec = System.currentTimeMillis() / 1000
        val values = ContentValues().apply {
            put(Mms.THREAD_ID, threadId)
            put(Mms.DATE, nowSec)
            put(Mms.DATE_SENT, if (conf.date > 0) conf.date else nowSec)
            put(Mms.MESSAGE_BOX, Mms.MESSAGE_BOX_INBOX)
            put(Mms.READ, 0)
            put(Mms.SEEN, 0)
            put(Mms.MESSAGE_TYPE, PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF)
            put(Mms.MMS_VERSION, conf.mmsVersion)
            put(Mms.SUBSCRIPTION_ID, subId)
            conf.messageId?.let { put(Mms.MESSAGE_ID, String(it)) }
            conf.transactionId?.let { put(Mms.TRANSACTION_ID, String(it)) }
            conf.contentType?.let { put(Mms.CONTENT_TYPE, String(it)) }
            conf.subject?.let {
                put(Mms.SUBJECT, it.string)
                put(Mms.SUBJECT_CHARSET, it.characterSet)
            }
        }
        val msgUri = cr.insert(Mms.Inbox.CONTENT_URI, values) ?: return null
        val msgId = ContentUris.parseId(msgUri)

        insertAddr(cr, msgId, from, PduHeaders.FROM)
        to.forEach { insertAddr(cr, msgId, it, PduHeaders.TO) }
        cc.forEach { insertAddr(cr, msgId, it, PduHeaders.CC) }
        conf.body?.let { writeParts(cr, msgId, it) }

        val text = conf.body?.let(::textOf).orEmpty().ifBlank { conf.subject?.string.orEmpty() }
        return Incoming(msgId, threadId, from, text)
    }

    /** Stores an outgoing MMS in the outbox; [markSent] moves it once the platform reports back. */
    fun insertOutbox(context: Context, address: String, body: PduBody, subId: Int): Uri? {
        val cr = context.contentResolver
        val values = ContentValues().apply {
            put(Mms.THREAD_ID, Threads.getOrCreateThreadId(context, address))
            put(Mms.DATE, System.currentTimeMillis() / 1000)
            put(Mms.MESSAGE_BOX, Mms.MESSAGE_BOX_OUTBOX)
            put(Mms.READ, 1)
            put(Mms.SEEN, 1)
            put(Mms.MESSAGE_TYPE, PduHeaders.MESSAGE_TYPE_SEND_REQ)
            put(Mms.MMS_VERSION, PduHeaders.CURRENT_MMS_VERSION)
            put(Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related")
            put(Mms.MESSAGE_CLASS, PduHeaders.MESSAGE_CLASS_PERSONAL_STR)
            put(Mms.SUBSCRIPTION_ID, subId)
        }
        val msgUri = cr.insert(Mms.Outbox.CONTENT_URI, values) ?: return null
        val msgId = ContentUris.parseId(msgUri)
        insertAddr(cr, msgId, PduHeaders.FROM_INSERT_ADDRESS_TOKEN_STR, PduHeaders.FROM)
        insertAddr(cr, msgId, address, PduHeaders.TO)
        writeParts(cr, msgId, body)
        return msgUri
    }

    fun markSent(context: Context, msgUri: Uri, success: Boolean) {
        val box = if (success) Mms.MESSAGE_BOX_SENT else Mms.MESSAGE_BOX_FAILED
        context.contentResolver.update(msgUri, ContentValues().apply { put(Mms.MESSAGE_BOX, box) }, null, null)
    }

    private fun insertAddr(cr: ContentResolver, msgId: Long, address: String, type: Int) {
        val values = ContentValues().apply {
            put(Mms.Addr.ADDRESS, address)
            put(Mms.Addr.TYPE, type)
            put(Mms.Addr.CHARSET, CharacterSets.UTF_8)
        }
        cr.insert(Uri.parse("content://mms/$msgId/addr"), values)
    }

    private fun writeParts(cr: ContentResolver, msgId: Long, body: PduBody) {
        val partsUri = Uri.parse("content://mms/$msgId/part")
        for (i in 0 until body.partsNum) {
            val part = body.getPart(i)
            val type = part.contentType?.let { String(it) } ?: "application/octet-stream"
            val values = ContentValues().apply {
                put(Mms.Part.MSG_ID, msgId)
                put(Mms.Part.CONTENT_TYPE, type)
                part.contentId?.let { put(Mms.Part.CONTENT_ID, String(it)) }
                part.contentLocation?.let { put(Mms.Part.CONTENT_LOCATION, String(it)) }
                part.name?.let { put(Mms.Part.NAME, String(it)) }
                part.filename?.let { put(Mms.Part.FILENAME, String(it)) }
                if (part.charset != 0) put(Mms.Part.CHARSET, part.charset)
                if (isText(type)) put(Mms.Part.TEXT, decode(part))
            }
            val partUri = cr.insert(partsUri, values) ?: continue
            val data = part.data
            if (!isText(type) && data != null) {
                try {
                    cr.openOutputStream(partUri)?.use { it.write(data) }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write part data for mms $msgId", e)
                }
            }
        }
    }

    // ── Read ─────────────────────────────────────────────────────────────

    /** MMS in [threadId] older than [beforeMs], newest first, as chat messages. */
    fun threadMessages(context: Context, threadId: Long, limit: Int, beforeMs: Long): List<SmsMessage> {
        val cr = context.contentResolver
        val result = mutableListOf<SmsMessage>()
        cr.query(
            Mms.CONTENT_URI,
            arrayOf(Mms._ID, Mms.DATE, Mms.MESSAGE_BOX, Mms.READ, Mms.SUBJECT),
            "${Mms.THREAD_ID} = ? AND ${Mms.DATE} * 1000 < ?",
            arrayOf(threadId.toString(), beforeMs.toString()),
            "${Mms.DATE} DESC LIMIT $limit",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                result += toMessage(cr, id, threadId, c.getLong(1) * 1000, c.getInt(2), c.getInt(3) == 1, c.getString(4))
            }
        }
        return result
    }

    fun getMessage(context: Context, id: Long): SmsMessage? {
        val cr = context.contentResolver
        cr.query(
            ContentUris.withAppendedId(Mms.CONTENT_URI, id),
            arrayOf(Mms.THREAD_ID, Mms.DATE, Mms.MESSAGE_BOX, Mms.READ, Mms.SUBJECT),
            null, null, null,
        )?.use { c ->
            if (!c.moveToFirst()) return null
            return toMessage(cr, id, c.getLong(0), c.getLong(1) * 1000, c.getInt(2), c.getInt(3) == 1, c.getString(4))
        }
        return null
    }

    fun delete(context: Context, id: Long) {
        context.contentResolver.delete(ContentUris.withAppendedId(Mms.CONTENT_URI, id), null, null)
    }

    private fun toMessage(
        cr: ContentResolver, id: Long, threadId: Long, timestampMs: Long,
        box: Int, read: Boolean, subject: String?,
    ): SmsMessage {
        val inbox = box == Mms.MESSAGE_BOX_INBOX
        val texts = mutableListOf<String>()
        var image: String? = null
        cr.query(PART_URI, arrayOf(Mms.Part._ID, Mms.Part.CONTENT_TYPE, Mms.Part.TEXT),
            "${Mms.Part.MSG_ID} = ?", arrayOf(id.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                val type = c.getString(1).orEmpty()
                when {
                    type == "text/plain" -> c.getString(2)?.let { texts += it }
                    type.startsWith("image/") && image == null -> image = "$PART_URI/${c.getLong(0)}"
                }
            }
        }
        val sender = if (inbox) senderOf(cr, id) else ""
        return SmsMessage(
            id = "$ID_PREFIX$id",
            threadId = threadId,
            sender = sender,
            text = texts.joinToString("\n").ifBlank { subject.orEmpty() },
            timestamp = timestampMs,
            isSent = !inbox,
            isRead = read,
            imageUri = image,
            isFailed = box == Mms.MESSAGE_BOX_FAILED,
        )
    }

    private fun senderOf(cr: ContentResolver, id: Long): String {
        cr.query(Uri.parse("content://mms/$id/addr"), arrayOf(Mms.Addr.ADDRESS),
            "${Mms.Addr.TYPE} = ?", arrayOf(PduHeaders.FROM.toString()), null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0).orEmpty()
        }
        return ""
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun isText(type: String) = type.startsWith("text/") || type == "application/smil"

    /** Concatenated text/plain parts of an MMS body. */
    fun textOf(body: PduBody): String = (0 until body.partsNum)
        .map(body::getPart)
        .filter { it.contentType?.let { t -> String(t) } == "text/plain" }
        .joinToString("\n") { decode(it) }

    private fun decode(part: PduPart): String {
        val data = part.data ?: return ""
        return try {
            if (part.charset == CharacterSets.ANY_CHARSET) String(data, Charsets.UTF_8)
            else String(data, charset(CharacterSets.getMimeName(part.charset)))
        } catch (e: Exception) {
            String(data, Charsets.UTF_8)
        }
    }
}
