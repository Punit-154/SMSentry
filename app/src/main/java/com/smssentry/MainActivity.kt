package com.smssentry

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.navigation.compose.rememberNavController
import com.smssentry.sms.NotificationHelper
import com.smssentry.sms.defaultSmsRoleIntent
import com.smssentry.sms.isDefaultSmsApp
import com.smssentry.ui.navigation.SMSSentryNavGraph
import com.smssentry.ui.navigation.Screen
import com.smssentry.ui.theme.SMSSentryTheme
import com.smssentry.ui.theme.ThemeMode
import com.smssentry.ui.theme.ThemePreferenceRepository
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
    }

    private val requestSmsPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { permissions ->
        // Only SMS denials warrant the restricted-settings dialog; contacts/notifications are optional.
        if (permissions.any { (perm, granted) -> !granted && "SMS" in perm }) {
            showRestrictedSettingsDialog.value = true
        }
    }

    // Play policy: the default-handler prompt comes before any runtime permission request.
    private val requestRoleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { requestRuntimePermissions() }

    private val showRestrictedSettingsDialog = mutableStateOf(value = false)

    // Pending deep-link destination from notification tap
    private val pendingDeepLink = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            if (isDefaultSmsApp()) requestRuntimePermissions()
            else requestRoleLauncher.launch(defaultSmsRoleIntent(this))
        }

        // Handle deep-link from notification
        handleNotificationIntent(intent)

        setContent {
            val themeRepository = remember { ThemePreferenceRepository(applicationContext) }
            val themeMode by themeRepository.themeMode.collectAsState(initial = ThemeMode.SYSTEM)

            SMSSentryTheme(themeMode = themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val navController = rememberNavController()
                    SMSSentryNavGraph(
                        navController = navController,
                        themeRepository = themeRepository
                    )

                    // Navigate to deep-link destination when available
                    val deepLink = pendingDeepLink.value
                    LaunchedEffect(deepLink) {
                        if (deepLink != null) {
                            navController.navigate(deepLink) {
                                launchSingleTop = true
                            }
                            pendingDeepLink.value = null
                        }
                    }

                    if (showRestrictedSettingsDialog.value) {
                        AlertDialog(
                            onDismissRequest = { showRestrictedSettingsDialog.value = false },
                            title = { Text(stringResource(R.string.perm_sms_title)) },
                            text = {
                                Text(stringResource(R.string.perm_sms_desc))
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    showRestrictedSettingsDialog.value = false
                                    val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = Uri.fromParts("package", packageName, null)
                                    }
                                    startActivity(settingsIntent)
                                }) {
                                    Text(stringResource(R.string.open_settings))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showRestrictedSettingsDialog.value = false }) {
                                    Text(stringResource(R.string.cancel))
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNotificationIntent(intent)
    }

    /**
     * Extracts thread/sender info from notification intents and sets up navigation.
     */
    private fun handleNotificationIntent(intent: Intent?) {
        if (intent == null) return

        // 1. Notification tap deep-link
        val threadId = intent.getLongExtra(NotificationHelper.EXTRA_THREAD_ID, -1L)
        val sender = intent.getStringExtra(NotificationHelper.EXTRA_NOTIFICATION_SENDER)

        if (threadId > 0 && sender != null) {
            Log.d(TAG, "Deep-link: threadId=$threadId, sender=$sender")
            pendingDeepLink.value = Screen.Chat.createRoute(threadId, sender)
            intent.removeExtra(NotificationHelper.EXTRA_THREAD_ID)
            intent.removeExtra(NotificationHelper.EXTRA_NOTIFICATION_SENDER)
            return
        }

        // 2. SMS/MMS compose intents from other apps (Contacts, browser, etc.)
        handleSmsComposeIntent(intent)
    }

    /**
     * Handles ACTION_SENDTO (sms:/smsto:), ACTION_SEND (text/plain share),
     * and ACTION_VIEW (sms: URI) intents by navigating to the compose screen.
     */
    private fun handleSmsComposeIntent(intent: Intent) {
        val action = intent.action ?: return
        var recipient = ""
        var body = ""

        when (action) {
            Intent.ACTION_SENDTO, Intent.ACTION_VIEW -> {
                // Parse sms:, smsto:, mms:, mmsto: URIs
                val data = intent.data
                if (data != null) {
                    val scheme = data.scheme?.lowercase()
                    if (scheme in listOf("sms", "smsto", "mms", "mmsto")) {
                        recipient = data.schemeSpecificPart?.let { part ->
                            // Strip query params (e.g., "?body=hello")
                            part.split("?").firstOrNull()?.trim() ?: ""
                        } ?: ""
                    }
                }
                // Some apps put the body in the "sms_body" or "body" extra
                body = intent.getStringExtra("sms_body")
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)
                    ?: ""
            }

            Intent.ACTION_SEND -> {
                // Share intent — text shared from another app
                if (intent.type == "text/plain") {
                    body = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                }
            }

            else -> return
        }

        if (recipient.isNotBlank() || body.isNotBlank()) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "SMS compose intent: recipient=$recipient, body=${body.take(30)}")
            }
            val encodedRecipient = java.net.URLEncoder.encode(recipient, "UTF-8")
            pendingDeepLink.value = Screen.Compose.createRoute(encodedRecipient)
            // Clear the action so we don't re-navigate on config change
            intent.action = null
        }
    }

    /**
     * Runs after the role prompt. SMS permissions are only requested while we hold the role
     * (the role normally grants them already); notifications and contacts are asked either way.
     */
    private fun requestRuntimePermissions() {
        val wanted = buildList {
            if (isDefaultSmsApp()) {
                add(Manifest.permission.READ_SMS)
                add(Manifest.permission.RECEIVE_SMS)
                add(Manifest.permission.SEND_SMS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.READ_CONTACTS)
        }
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestSmsPermission.launch(missing.toTypedArray())
    }
}
