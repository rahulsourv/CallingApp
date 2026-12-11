package com.callingapp.data

import android.content.Context
import android.os.Build
import org.json.JSONObject

data class UserInfo(val id: Long, val username: String, val displayName: String) {
    companion object {
        fun from(o: JSONObject) = UserInfo(o.getLong("id"), o.getString("username"), o.optString("displayName", o.getString("username")))
    }
}

data class Conv(
    val id: Long,
    val kind: String, // "dm" | "group"
    val name: String,
    val members: List<Long>,
    val lastText: String?,
    val lastFrom: Long,
    val lastTs: Long,
    val lastMsgId: Long,
    val unread: Int,
) {
    val isGroup get() = kind == "group"
    fun peer(me: Long) = members.firstOrNull { it != me } ?: me
}

object MsgStatus {
    const val PENDING = 0
    const val SENT = 1
    const val DELIVERED = 2
    const val READ = 3
}

data class Msg(
    val localId: Long,
    val id: Long, // server id (0 while pending)
    val conv: Long,
    val from: Long,
    val clientId: String,
    val kind: String, // "text" | "call"
    val text: String,
    val ts: Long,
    val status: Int,
)

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("callingapp", Context.MODE_PRIVATE)

    var server: String
        get() = p.getString("server", null) ?: defaultServer()
        set(v) = p.edit().putString("server", v.trim()).apply()
    var token: String?
        get() = p.getString("token", null)
        set(v) = p.edit().putString("token", v).apply()
    var userId: Long
        get() = p.getLong("userId", 0)
        set(v) = p.edit().putLong("userId", v).apply()
    var username: String
        get() = p.getString("username", "") ?: ""
        set(v) = p.edit().putString("username", v).apply()
    var displayName: String
        get() = p.getString("displayName", "") ?: ""
        set(v) = p.edit().putString("displayName", v).apply()
    var lastEventId: Long
        get() = p.getLong("lastEventId", 0)
        set(v) = p.edit().putLong("lastEventId", v).apply()

    val serverHost get() = server.substringBefore(':')
    val serverPort get() = server.substringAfter(':', "8080").toIntOrNull() ?: 8080

    fun clearSession() = p.edit().remove("token").remove("userId").remove("username").remove("displayName").remove("lastEventId").apply()

    companion object {
        /** The emulator reaches the host PC at 10.0.2.2. */
        fun isEmulator() = Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu") ||
            Build.MODEL.contains("sdk_gphone") || Build.PRODUCT.contains("sdk")
        fun defaultServer() = if (isEmulator()) "10.0.2.2:8080" else "192.168.0.193:8080"
    }
}
