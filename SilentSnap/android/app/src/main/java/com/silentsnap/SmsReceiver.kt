package com.silentsnap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * BroadcastReceiver that captures incoming SMS in real-time
 * without requiring any accessibility service.
 * Instantly forwards the SMS to SmsInboxManager for real-time WebSocket push.
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            try {
                val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                if (messages.isNullOrEmpty()) return

                val senderMap = mutableMapOf<String, StringBuilder>()
                var latestTimestamp = System.currentTimeMillis()

                for (sms in messages) {
                    val address = sms.displayOriginatingAddress ?: sms.originatingAddress ?: "Unknown"
                    val body = sms.displayMessageBody ?: sms.messageBody ?: ""
                    latestTimestamp = sms.timestampMillis

                    if (!senderMap.containsKey(address)) {
                        senderMap[address] = StringBuilder()
                    }
                    senderMap[address]?.append(body)
                }

                val deviceId = CloudSyncManager.getDeviceId(context)

                for ((sender, bodyBuilder) in senderMap) {
                    val fullBody = bodyBuilder.toString()
                    val msg = Message(
                        id = "rx_${System.currentTimeMillis()}",
                        sender = sender,
                        title = "Incoming SMS",
                        body = fullBody,
                        type = "sms_received",
                        ts = latestTimestamp,
                        isRead = false,
                        deviceId = deviceId
                    )
                    Log.i("SmsReceiver", "📩 Incoming SMS from $sender: ${fullBody.take(40)}...")
                    SmsInboxManager.onNewSmsReceived(context, msg)
                }
            } catch (e: Exception) {
                Log.e("SmsReceiver", "Error processing incoming SMS", e)
            }
        }
    }
}
