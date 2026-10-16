package com.silentsnap

import org.json.JSONObject

/**
 * In-memory model representing a phone call record.
 * Lives purely in memory (zero DB, zero disk wear).
 */
data class CallRecord(
    val id: String,
    val number: String,
    val name: String = "Unknown",
    val type: String = "incoming", // "incoming", "outgoing", "missed", "rejected", "blocked", "voicemail"
    val rawType: Int = 1,
    val date: Long = System.currentTimeMillis(),
    val duration: Long = 0L, // in seconds
    val formattedDuration: String = "0s",
    val deviceId: String = ""
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("number", number)
            put("name", name)
            put("type", type)
            put("rawType", rawType)
            put("date", date)
            put("duration", duration)
            put("formattedDuration", formattedDuration)
            put("deviceId", deviceId)
        }
    }

    companion object {
        fun formatDuration(seconds: Long, type: String): String {
            if (type == "missed" || type == "rejected" || type == "blocked" || seconds <= 0) {
                return if (type == "missed") "Missed" else if (type == "rejected") "Rejected" else "0s"
            }
            val mins = seconds / 60
            val secs = seconds % 60
            val hrs = mins / 60
            val remMins = mins % 60

            return when {
                hrs > 0 -> "${hrs}h ${remMins}m ${secs}s"
                mins > 0 -> "${mins}m ${secs}s"
                else -> "${secs}s"
            }
        }

        fun fromJsonObject(obj: JSONObject): CallRecord {
            val dur = obj.optLong("duration", 0L)
            val typ = obj.optString("type", "incoming")
            return CallRecord(
                id = obj.optString("id", System.currentTimeMillis().toString()),
                number = obj.optString("number", "Unknown"),
                name = obj.optString("name", "Unknown"),
                type = typ,
                rawType = obj.optInt("rawType", 1),
                date = obj.optLong("date", System.currentTimeMillis()),
                duration = dur,
                formattedDuration = obj.optString("formattedDuration", formatDuration(dur, typ)),
                deviceId = obj.optString("deviceId", "")
            )
        }
    }
}
