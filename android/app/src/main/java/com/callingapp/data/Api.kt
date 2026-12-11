package com.callingapp.data

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Plain HTTP calls to our server (account + user search). Call from a background thread. */
class Api(private val prefs: Prefs) {

    class ApiError(msg: String) : IOException(msg)

    data class Session(val token: String, val user: UserInfo, val isNew: Boolean = false)
    data class AuthConfig(val firebase: Boolean, val devOtp: Boolean)

    fun authConfig(): AuthConfig = request("GET", "/api/auth/config", null).let { AuthConfig(it.optBoolean("firebase"), it.optBoolean("devOtp")) }

    fun otpStart(phone: String) { post("/api/auth/otp/start", JSONObject().put("phone", phone)) }

    fun otpVerify(phone: String, code: String): Session =
        session(post("/api/auth/otp/verify", JSONObject().put("phone", phone).put("code", code)))

    fun emailRegister(email: String, password: String): Session =
        session(post("/api/auth/email/register", JSONObject().put("email", email).put("password", password)))

    fun emailLogin(email: String, password: String): Session =
        session(post("/api/auth/email/login", JSONObject().put("email", email).put("password", password)))

    fun firebaseLogin(idToken: String): Session = session(post("/api/auth/firebase", JSONObject().put("idToken", idToken)))

    fun setName(name: String): UserInfo = UserInfo.from(post("/api/profile", JSONObject().put("displayName", name)).getJSONObject("user"))

    fun register(username: String, display: String, password: String): Session =
        session(post("/api/register", JSONObject().put("username", username).put("displayName", display).put("password", password)))

    fun login(username: String, password: String): Session =
        session(post("/api/login", JSONObject().put("username", username).put("password", password)))

    fun searchUsers(q: String): List<UserInfo> {
        val res = request("GET", "/api/users?q=" + URLEncoder.encode(q, "UTF-8"), null)
        val arr = res.getJSONArray("users")
        return (0 until arr.length()).map { UserInfo.from(arr.getJSONObject(it)) }
    }

    private fun session(o: JSONObject) = Session(o.getString("token"), UserInfo.from(o.getJSONObject("user")), o.optBoolean("isNew"))

    private fun post(path: String, body: JSONObject) = request("POST", path, body)

    private fun request(method: String, path: String, body: JSONObject?): JSONObject {
        val c = URL("http://${prefs.server}$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 8000
            c.readTimeout = 15000
            prefs.token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (code !in 200..299) throw ApiError(json.optString("error", "HTTP $code"))
            return json
        } catch (e: ApiError) {
            throw e
        } catch (e: IOException) {
            throw ApiError("Can't reach server ${prefs.server} (${e.message})")
        } finally {
            c.disconnect()
        }
    }
}
