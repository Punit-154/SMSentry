package com.smssentry.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import com.smssentry.mms.MmsTransport
import com.smssentry.mms.lib.pdu.NotificationInd
import com.smssentry.mms.lib.pdu.PduParser

/**
 * Receives the WAP push announcing a new MMS (M-Notification.ind) and starts the download.
 * The message itself arrives later at [com.smssentry.mms.MmsResultReceiver].
 */
class MmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val data = intent.getByteArrayExtra("data") ?: return
        val subId = intent.getIntExtra(
            "android.telephony.extra.SUBSCRIPTION_INDEX",
            intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID),
        )
        when (val pdu = PduParser(data, true).parse()) {
            is NotificationInd -> try {
                MmsTransport.download(context, pdu, subId)
            } catch (e: Exception) {
                Log.e(TAG, "Could not start MMS download", e)
            }
            null -> Log.w(TAG, "Unparseable WAP push")
            // Delivery/read reports are not shown in the UI yet.
            else -> Log.d(TAG, "Ignoring WAP push type ${pdu.messageType}")
        }
    }

    private companion object {
        const val TAG = "MmsReceiver"
    }
}
