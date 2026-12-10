package com.smssentry.mms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SubscriptionManager
import android.util.Log
import com.smssentry.data.util.ContactResolver
import com.smssentry.mms.lib.pdu.PduParser
import com.smssentry.mms.lib.pdu.RetrieveConf
import com.smssentry.sms.NotificationHelper
import com.smssentry.sms.SmsReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/** Receives the platform's result for MMS downloads and sends started by [MmsTransport]. */
class MmsResultReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        val file = intent.getStringExtra(MmsTransport.EXTRA_FILE)?.let(::File)
        val ok = resultCode == Activity.RESULT_OK
        val pending = goAsync()
        scope.launch {
            try {
                when (intent.action) {
                    MmsTransport.ACTION_DOWNLOADED -> onDownloaded(context, intent, file, ok)
                    MmsTransport.ACTION_SENT -> intent.getStringExtra(MmsTransport.EXTRA_MSG_URI)
                        ?.let { MmsStore.markSent(context, Uri.parse(it), ok) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "MMS result handling failed for ${intent.action}", e)
            } finally {
                file?.delete()
                pending.finish()
            }
        }
    }

    private suspend fun onDownloaded(context: Context, intent: Intent, file: File?, ok: Boolean) {
        val subId = intent.getIntExtra(MmsTransport.EXTRA_SUB_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val conf = file?.takeIf { ok && it.length() > 0 }
            ?.let { PduParser(it.readBytes(), true).parse() as? RetrieveConf }

        if (conf == null) {
            // ponytail: no automatic retry; the carrier usually re-sends the notification.
            // Add a stored NotificationInd + retry worker if users report missing MMS.
            Log.e(TAG, "MMS download failed (resultCode ok=$ok)")
            val from = intent.getStringExtra(MmsTransport.EXTRA_FROM) ?: "Unknown"
            NotificationHelper.showNewMessageNotification(
                context = context,
                sender = from,
                displayName = ContactResolver(context.applicationContext).getDisplayName(from),
                body = "Multimedia message could not be downloaded",
                threadId = from.hashCode().toLong(),
            )
            return
        }

        val incoming = MmsStore.persistInbox(context, conf, subId) ?: return
        intent.getByteArrayExtra(MmsTransport.EXTRA_TRANSACTION_ID)?.let {
            MmsTransport.sendNotifyResp(context, it, subId)
        }
        SmsReceiver.classifyAndNotify(
            context = context,
            contactResolver = ContactResolver(context.applicationContext),
            sender = incoming.sender,
            body = incoming.text.ifBlank { "Multimedia message" },
            knownThreadId = incoming.threadId,
        )
    }

    private companion object {
        const val TAG = "MmsResultReceiver"
    }
}
