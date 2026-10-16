package com.silentsnap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Secret code receiver to launch SilentSnap when dialed from the phone app (*#*#7627#*#*).
 * 7627 spells "SNAP" on a phone keypad.
 */
class SecretCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if ("android.provider.Telephony.SECRET_CODE" == action || "android.telephony.action.SECRET_CODE" == action) {
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(launchIntent)
        }
    }
}
