package com.smssentry.mms

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.FileProvider
import com.smssentry.mms.lib.pdu.CharacterSets
import com.smssentry.mms.lib.pdu.EncodedStringValue
import com.smssentry.mms.lib.pdu.GenericPdu
import com.smssentry.mms.lib.pdu.NotificationInd
import com.smssentry.mms.lib.pdu.NotifyRespInd
import com.smssentry.mms.lib.pdu.PduBody
import com.smssentry.mms.lib.pdu.PduComposer
import com.smssentry.mms.lib.pdu.PduHeaders
import com.smssentry.mms.lib.pdu.PduPart
import com.smssentry.mms.lib.pdu.SendReq
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Moves MMS PDUs between us and the platform MMS service via SmsManager. The platform does
 * the carrier/APN work; we only compose and parse PDUs. Results arrive at [MmsResultReceiver].
 * Pattern follows AOSP Messaging's MmsSender.
 */
object MmsTransport {

    private const val TAG = "MmsTransport"
    const val ACTION_DOWNLOADED = "com.smssentry.MMS_DOWNLOADED"
    const val ACTION_SENT = "com.smssentry.MMS_SENT"
    const val EXTRA_FILE = "mms_file"
    const val EXTRA_SUB_ID = "mms_sub_id"
    const val EXTRA_TRANSACTION_ID = "mms_tx_id"
    const val EXTRA_FROM = "mms_from"
    const val EXTRA_MSG_URI = "mms_msg_uri"

    private const val DEFAULT_MAX_SIZE = 300 * 1024
    private const val MAX_IMAGE_EDGE = 1280

    // ── Download ─────────────────────────────────────────────────────────

    /** Asks the platform to fetch the MMS that [ind] announces. */
    fun download(context: Context, ind: NotificationInd, subId: Int) {
        val location = ind.contentLocation?.let { String(it) } ?: run {
            Log.w(TAG, "M-Notification.ind without content location")
            return
        }
        val file = newTempFile(context, "dl")
        val uri = uriFor(context, file)
        val pi = resultIntent(context, ACTION_DOWNLOADED, uri, file) {
            putExtra(EXTRA_SUB_ID, subId)
            putExtra(EXTRA_TRANSACTION_ID, ind.transactionId)
            putExtra(EXTRA_FROM, ind.from?.string)
        }
        smsManager(context, subId).downloadMultimediaMessage(context, location, uri, null, pi)
    }

    /** M-NotifyResp.ind: tells the carrier the message was retrieved so it stops re-notifying. */
    fun sendNotifyResp(context: Context, transactionId: ByteArray, subId: Int) {
        sendPdu(context, NotifyRespInd(PduHeaders.CURRENT_MMS_VERSION, transactionId, PduHeaders.STATUS_RETRIEVED), subId, null)
    }

    // ── Send ─────────────────────────────────────────────────────────────

    /**
     * Sends text and/or an image to [address] as MMS. The image is downscaled and re-encoded
     * as JPEG until the whole message fits the carrier's size limit.
     * Returns false if nothing could be sent (bad image, too large, provider refused).
     */
    fun send(context: Context, address: String, text: String, imageUri: Uri?, subId: Int = defaultSubId()): Boolean {
        val manager = smsManager(context, subId)
        val maxSize = manager.carrierConfigValues
            ?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, DEFAULT_MAX_SIZE) ?: DEFAULT_MAX_SIZE
        val image = imageUri?.let { loadJpeg(context, it, maxSize - 16 * 1024) ?: return false }

        val body = buildBody(text, image)
        val req = SendReq().apply {
            setTo(arrayOf(EncodedStringValue(address)))
            date = System.currentTimeMillis() / 1000
            setBody(body)
            setMessageClass(PduHeaders.MESSAGE_CLASS_PERSONAL_STR.toByteArray())
            expiry = 7 * 24 * 3600L
            priority = PduHeaders.PRIORITY_NORMAL
            deliveryReport = PduHeaders.VALUE_NO
            readReport = PduHeaders.VALUE_NO
            messageSize = (0 until body.partsNum).sumOf { (body.getPart(it).data?.size ?: 0).toLong() }
        }
        val msgUri = MmsStore.insertOutbox(context, address, body, subId) ?: return false
        if (!sendPdu(context, req, subId, msgUri, maxSize)) {
            MmsStore.markSent(context, msgUri, success = false)
            return false
        }
        return true
    }

    private fun buildBody(text: String, jpeg: ByteArray?): PduBody {
        val smil = buildString {
            append("<smil><head><layout><root-layout/>")
            if (jpeg != null) append("""<region id="Image" fit="meet" top="0" left="0" height="80%" width="100%"/>""")
            if (text.isNotBlank()) append("""<region id="Text" top="80%" left="0" height="20%" width="100%"/>""")
            append("</layout></head><body><par dur=\"5000ms\">")
            if (jpeg != null) append("""<img src="image0.jpg" region="Image"/>""")
            if (text.isNotBlank()) append("""<text src="text0.txt" region="Text"/>""")
            append("</par></body></smil>")
        }
        return PduBody().apply {
            addPart(part("application/smil", "smil", "smil.xml", smil.toByteArray()))
            if (jpeg != null) addPart(part("image/jpeg", "image0", "image0.jpg", jpeg))
            if (text.isNotBlank()) addPart(part("text/plain", "text0", "text0.txt", text.toByteArray()).apply {
                charset = CharacterSets.UTF_8
            })
        }
    }

    private fun part(type: String, id: String, location: String, data: ByteArray) = PduPart().apply {
        contentType = type.toByteArray()
        contentId = "<$id>".toByteArray()
        contentLocation = location.toByteArray()
        name = location.toByteArray()
        this.data = data
    }

    /** Decodes [uri], scales to [MAX_IMAGE_EDGE], then lowers JPEG quality until under [maxBytes]. */
    private fun loadJpeg(context: Context, uri: Uri, maxBytes: Int): ByteArray? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_EDGE * 2) sample *= 2
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: error("undecodable image")
        val scale = MAX_IMAGE_EDGE.toFloat() / maxOf(decoded.width, decoded.height)
        val bitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
        } else decoded

        var quality = 85
        var bytes: ByteArray
        do {
            bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
            quality -= 10
        } while (bytes.size > maxBytes && quality >= 15)
        bytes.takeIf { it.size <= maxBytes }
    } catch (e: Exception) {
        Log.e(TAG, "Could not prepare image for MMS", e)
        null
    }

    // ── Plumbing ─────────────────────────────────────────────────────────

    private fun sendPdu(context: Context, pdu: GenericPdu, subId: Int, msgUri: Uri?, maxSize: Int = Int.MAX_VALUE): Boolean {
        val bytes = PduComposer(context, pdu).make() ?: run {
            Log.e(TAG, "PduComposer failed")
            return false
        }
        if (bytes.size > maxSize) {
            Log.e(TAG, "MMS too large: ${bytes.size} > $maxSize")
            return false
        }
        val file = newTempFile(context, "tx").apply { writeBytes(bytes) }
        val uri = uriFor(context, file)
        val pi = resultIntent(context, ACTION_SENT, uri, file) {
            msgUri?.let { putExtra(EXTRA_MSG_URI, it.toString()) }
        }
        smsManager(context, subId).sendMultimediaMessage(context, uri, null, null, pi)
        return true
    }

    private fun newTempFile(context: Context, prefix: String): File =
        File(context.cacheDir, "mms").apply { mkdirs() }
            .let { File(it, "$prefix-${System.nanoTime()}.pdu") }
            .apply { createNewFile() }

    private fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.mmsfiles", file)

    /** The content URI doubles as intent data so concurrent requests get distinct PendingIntents. */
    private fun resultIntent(context: Context, action: String, uri: Uri, file: File, extras: Intent.() -> Unit): PendingIntent {
        val intent = Intent(action, uri, context, MmsResultReceiver::class.java)
            .putExtra(EXTRA_FILE, file.absolutePath)
            .apply(extras)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun defaultSubId(): Int = SubscriptionManager.getDefaultSmsSubscriptionId()

    fun smsManager(context: Context, subId: Int): SmsManager {
        val valid = subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (valid) base.createForSubscriptionId(subId) else base
        } else {
            @Suppress("DEPRECATION")
            if (valid) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
        }
    }
}
