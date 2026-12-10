package com.smssentry.sms

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat

/** True while SMSentry holds the default SMS role. */
fun Context.isDefaultSmsApp(): Boolean =
    Telephony.Sms.getDefaultSmsPackage(this) == packageName

/** Intent that asks the user to make SMSentry the default SMS app. Launch it for result. */
fun defaultSmsRoleIntent(context: Context): Intent =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        context.getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS)
    } else {
        Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
            .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, context.packageName)
    }

/**
 * Play policy (default SMS handler): SMS data may only be read while we hold the role.
 * Every SMS-provider read must go through this check.
 */
fun Context.canReadSms(): Boolean =
    isDefaultSmsApp() &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
