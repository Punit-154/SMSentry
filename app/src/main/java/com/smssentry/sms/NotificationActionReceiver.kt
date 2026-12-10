package com.smssentry.sms

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.smssentry.BuildConfig
import androidx.core.app.RemoteInput
import com.smssentry.data.repository.SmsRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles notification direct reply and mark-as-read actions.
 *
 * Actions:
 * - REPLY: Sends the reply through SmsRepository.sendSms (sends + saves to the provider)
 * - MARK_READ: Marks all messages in the thread as read
 */
class NotificationActionReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps { fun smsRepository(): SmsRepository }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        private const val TAG = "NotifActionReceiver"

        const val ACTION_REPLY = "com.smssentry.ACTION_REPLY"
        const val ACTION_MARK_READ = "com.smssentry.ACTION_MARK_READ"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_REPLY -> handleReply(context, intent)
            ACTION_MARK_READ -> handleMarkRead(context, intent)
        }
    }

    private fun handleReply(context: Context, intent: Intent) {
        val sender = intent.getStringExtra(NotificationHelper.EXTRA_NOTIFICATION_SENDER)
        val threadId = intent.getLongExtra(NotificationHelper.EXTRA_THREAD_ID, -1)

        if (sender.isNullOrBlank()) {
            Log.e(TAG, "Reply action: missing sender address")
            return
        }

        // Extract reply text from RemoteInput
        val remoteInput = RemoteInput.getResultsFromIntent(intent)
        val replyText = remoteInput?.getCharSequence(NotificationHelper.KEY_TEXT_REPLY)?.toString()

        if (replyText.isNullOrBlank()) {
            Log.e(TAG, "Reply action: empty reply text")
            return
        }

        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Sending reply to $sender: ${replyText.take(50)}...")
        }

        val pending = goAsync()
        scope.launch {
            try {
                val repo = EntryPointAccessors.fromApplication(context, Deps::class.java).smsRepository()
                if (!repo.sendSms(sender, replyText)) {
                    Log.e(TAG, "Reply to thread $threadId failed")
                    return@launch
                }
                // Replace the conversation notification with a short-lived "Reply sent" one
                val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notificationId = sender.hashCode()
                notifManager.notify(
                    notificationId,
                    androidx.core.app.NotificationCompat.Builder(context, NotificationHelper.CHANNEL_NEW_SMS)
                        .setSmallIcon(com.smssentry.R.drawable.ic_launcher_foreground)
                        .setContentText("Reply sent")
                        .setTimeoutAfter(2000)
                        .build()
                )
            } finally {
                pending.finish()
            }
        }
    }

    private fun handleMarkRead(context: Context, intent: Intent) {
        val threadId = intent.getLongExtra(NotificationHelper.EXTRA_THREAD_ID, -1)
        val sender = intent.getStringExtra(NotificationHelper.EXTRA_NOTIFICATION_SENDER)

        if (threadId <= 0) {
            Log.e(TAG, "Mark-read action: invalid threadId=$threadId")
            return
        }

        try {
            val values = ContentValues().apply {
                put(Telephony.Sms.READ, 1)
            }
            val updated = context.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                values,
                "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0",
                arrayOf(threadId.toString())
            )
            Log.d(TAG, "Marked $updated messages as read in thread $threadId")

            // Dismiss the notification
            if (!sender.isNullOrBlank()) {
                NotificationHelper.cancelNotification(context, sender)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark thread $threadId as read", e)
        }
    }
}
