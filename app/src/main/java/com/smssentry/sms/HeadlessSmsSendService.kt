package com.smssentry.sms

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.telephony.TelephonyManager
import android.util.Log
import com.smssentry.data.repository.SmsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Handles "Respond via message" from the incoming-call screen (required for the default SMS role).
 * Intent: data = smsto:<number>[;<number>...], EXTRA_TEXT = message body.
 */
@AndroidEntryPoint
class HeadlessSmsSendService : Service() {

    @Inject lateinit var smsRepository: SmsRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        val recipients = intent?.data?.schemeSpecificPart
            ?.substringBefore('?')
            ?.split(';', ',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        if (intent?.action != TelephonyManager.ACTION_RESPOND_VIA_MESSAGE || text.isNullOrBlank() || recipients.isEmpty()) {
            Log.w(TAG, "Ignoring respond-via-message: missing recipient or text")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        scope.launch {
            try {
                recipients.forEach { smsRepository.sendSms(it, text) }
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "HeadlessSmsSendService"
    }
}
