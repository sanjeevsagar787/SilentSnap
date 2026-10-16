package com.silentsnap

import org.json.JSONObject

/**
 * In-memory model representing an inbox / SMS message.
 * No persistence – lives purely in memory (zero DB, zero disk wear).
 */
data class Message(
    val id: String,
    val sender: String,
    val title: String = "",
    val body: String,
    val type: String = "sms_inbox", // "sms_inbox", "sms_received", "info"
    val ts: Long = System.currentTimeMillis(),
    var isRead: Boolean = false,
    val deviceId: String = ""
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("sender", sender)
            put("title", title)
            put("body", body)
            put("type", type)
            put("ts", ts)
            put("isRead", isRead)
            put("deviceId", deviceId)
        }
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): Message {
            return Message(
                id = obj.optString("id", System.currentTimeMillis().toString()),
                sender = obj.optString("sender", "Unknown"),
                title = obj.optString("title", ""),
                body = obj.optString("body", ""),
                type = obj.optString("type", "sms_inbox"),
                ts = obj.optLong("ts", System.currentTimeMillis()),
                isRead = obj.optBoolean("isRead", false),
                deviceId = obj.optString("deviceId", "")
            )
        }
    }
}
