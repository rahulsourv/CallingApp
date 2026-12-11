package com.callingapp.data

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The chat engine: keeps one WebSocket to our server, syncs events into SQLite,
 * queues outgoing messages while offline, and sends delivery/read receipts.
 * All state changes are announced to listeners on the main thread.
 */
class Repo(val prefs: Prefs, val db: Db, private val notifier: (Msg) -> Unit) : WsClient.Listener {

    enum class Conn { OFFLINE, CONNECTING, ONLINE }

    fun interface Listener { fun onChange(kind: String, conv: Long) }

    val api = Api(prefs)
    @Volatile var conn = Conn.OFFLINE; private set
    val users = ConcurrentHashMap<Long, UserInfo>()
    val online = ConcurrentHashMap<Long, Boolean>()
    val lastSeen = ConcurrentHashMap<Long, Long>()
    val typing = ConcurrentHashMap<Long, Pair<Long, Long>>() // conv -> (user, untilMs)
    @Volatile var activeConv = 0L
    /** The app is on screen. The server pushes (wakes the phone) only while it's not. */
    @Volatile var foreground = false
        set(v) { field = v; io.execute { send(JSONObject().put("t", "fg").put("on", v)) } }
    var callHandler: ((JSONObject) -> Unit)? = null

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadScheduledExecutor()
    private var ws: WsClient? = null
    private var backoffMs = 1000L
    private var stopped = true
    private val reqSeq = AtomicInteger()
    private val pendingReqs = ConcurrentHashMap<String, (Long?) -> Unit>()
    private var lastTypingSent = 0L

    val me get() = prefs.userId
    val loggedIn get() = prefs.token != null

    init {
        users.putAll(db.users())
        io.scheduleWithFixedDelay({ if (conn == Conn.ONLINE) ws?.ping() }, 25, 25, TimeUnit.SECONDS)
    }

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)
    private fun notify(kind: String, conv: Long = 0) = main.post { listeners.forEach { it.onChange(kind, conv) } }

    // ------------------------------------------------------------------ session

    fun onLoggedIn(s: Api.Session) {
        prefs.token = s.token
        prefs.userId = s.user.id
        prefs.username = s.user.username
        prefs.displayName = s.user.displayName
        prefs.lastEventId = 0
        db.clearAll()
        users.clear()
        users[s.user.id] = s.user
        db.putUser(s.user)
        start()
    }

    /** Our own name changed (profile screen). */
    fun onProfile(u: UserInfo) {
        prefs.displayName = u.displayName
        users[u.id] = u
        db.putUser(u)
        notify("users")
    }

    val needsProfile get() = loggedIn && (prefs.displayName.isBlank() || prefs.displayName == prefs.username && (prefs.username.startsWith("+") || '@' in prefs.username))

    fun start() {
        if (!loggedIn) return
        stopped = false
        io.execute { connect() }
    }

    /** This phone's Firebase Cloud Messaging token: the server uses it to wake us. */
    fun registerPush(token: String) {
        prefs.pushToken = token
        io.execute { if (loggedIn) send(JSONObject().put("t", "push").put("token", token)) }
    }

    fun logout() {
        val pt = prefs.pushToken
        prefs.pushToken = ""
        stopped = true
        val w = ws
        io.execute {
            if (pt.isNotEmpty()) send(JSONObject().put("t", "unpush").put("token", pt))
            w?.close()
        }
        prefs.clearSession()
        io.execute { db.clearAll() }
        users.clear()
    }

    private fun connect() {
        if (stopped || conn != Conn.OFFLINE) return
        conn = Conn.CONNECTING
        notify("conn")
        ws = WsClient(prefs.serverHost, prefs.serverPort, "/ws?token=${prefs.token}", this, prefs.secure).also { it.connect() }
    }

    /** Reconnect right away (e.g. app came to foreground or network changed). */
    fun kick() = io.execute {
        backoffMs = 1000
        if (conn == Conn.OFFLINE) connect()
    }

    override fun onOpen() {
        backoffMs = 1000
        send(JSONObject().put("t", "sync").put("after", prefs.lastEventId))
        send(JSONObject().put("t", "fg").put("on", foreground))
        prefs.pushToken.takeIf { it.isNotEmpty() }?.let { send(JSONObject().put("t", "push").put("token", it)) }
    }

    override fun onText(text: String) {
        io.execute {
            try { handle(JSONObject(text)) } catch (e: Exception) { Log.w(TAG, "bad message", e) }
        }
    }

    override fun onClosed(reason: String) {
        Log.i(TAG, "connection closed: $reason")
        conn = Conn.OFFLINE
        notify("conn")
        if (!stopped) {
            io.schedule({ connect() }, backoffMs, TimeUnit.MILLISECONDS)
            backoffMs = (backoffMs * 2).coerceAtMost(30_000)
        }
    }

    private fun send(o: JSONObject): Boolean = ws?.send(o.toString()) ?: false

    // ------------------------------------------------------------------ incoming

    private fun handle(o: JSONObject) {
        when (o.getString("t")) {
            "users" -> {
                val arr = o.getJSONArray("users")
                for (i in 0 until arr.length()) {
                    val u = UserInfo.from(arr.getJSONObject(i)); users[u.id] = u; db.putUser(u)
                }
                notify("users")
            }
            "events" -> {
                val arr = o.getJSONArray("events")
                for (i in 0 until arr.length()) apply(arr.getJSONObject(i), live = false)
                notify("convs")
            }
            "event" -> apply(o.getJSONObject("event"), live = true)
            "synced" -> {
                o.optJSONObject("presence")?.let { p ->
                    for (k in p.keys()) {
                        val v = p.getJSONObject(k)
                        online[k.toLong()] = v.optBoolean("online"); lastSeen[k.toLong()] = v.optLong("lastSeen")
                    }
                }
                conn = Conn.ONLINE
                flushPending()
                for (c in db.convs(me)) sendDelivered(c.id)
                if (activeConv != 0L && foreground) markRead(activeConv)
                notify("conn"); notify("convs")
            }
            "ack" -> {
                db.markAcked(o.getString("clientId"), o.getLong("id"))
                notify("msg", o.optLong("conv"))
            }
            "presence" -> {
                val u = o.getLong("user")
                online[u] = o.getBoolean("online"); lastSeen[u] = o.optLong("lastSeen")
                notify("presence")
            }
            "typing" -> {
                val conv = o.getLong("conv")
                typing[conv] = o.getLong("user") to System.currentTimeMillis() + 4000
                notify("typing", conv)
                main.postDelayed({ notify("typing", conv) }, 4100)
            }
            "conv_ok" -> {
                val c = o.getJSONObject("conv")
                saveConv(c)
                notify("convs")
                pendingReqs.remove(o.optString("req"))?.let { cb -> main.post { cb(c.getLong("id")) } }
            }
            "error" -> {
                pendingReqs.remove(o.optString("req"))?.let { cb -> main.post { cb(null) } }
                Log.w(TAG, "server error: ${o.optString("error")}")
            }
            "call" -> callHandler?.let { h -> main.post { h(o) } }
        }
    }

    private fun saveConv(c: JSONObject) {
        val m = c.getJSONArray("members")
        db.putConv(c.getLong("id"), c.getString("kind"), c.optString("name"), (0 until m.length()).map { m.getLong(it) }, c.optLong("created"))
    }

    private fun apply(e: JSONObject, live: Boolean) {
        val id = e.getLong("id")
        when (e.getString("kind")) {
            "conv" -> { saveConv(e.getJSONObject("conv")); if (live) notify("convs") }
            "msg" -> {
                val m = e.getJSONObject("msg")
                val conv = m.getLong("conv")
                val from = m.getLong("from")
                db.putServerMessage(m.getLong("id"), conv, from, m.optString("clientId"), m.optString("kind", "text"),
                    m.getString("text"), m.getLong("ts"), MsgStatus.SENT)
                if (live) {
                    notify("msg", conv)
                    if (from != me) {
                        typing.remove(conv)
                        if (activeConv == conv && foreground) markRead(conv) else sendDelivered(conv)
                        if (!(foreground && activeConv == conv)) {
                            notifier(Msg(0, m.getLong("id"), conv, from, "", m.optString("kind", "text"), m.getString("text"), m.getLong("ts"), 0))
                        }
                    }
                }
            }
            "receipt" -> {
                val r = e.getJSONObject("receipt")
                db.putReceipt(r.getLong("conv"), r.getLong("user"), r.getString("state"), r.getLong("upTo"))
                if (live) notify("receipt", r.getLong("conv"))
            }
        }
        if (id > prefs.lastEventId) prefs.lastEventId = id
    }

    // ------------------------------------------------------------------ outgoing

    fun sendMessage(conv: Long, text: String, kind: String = "text") = io.execute {
        val clientId = UUID.randomUUID().toString()
        db.insertPending(conv, me, clientId, kind, text, System.currentTimeMillis())
        notify("msg", conv)
        if (conn == Conn.ONLINE) send(msgJson(conv, clientId, kind, text))
    }

    private fun msgJson(conv: Long, clientId: String, kind: String, text: String) =
        JSONObject().put("t", "send").put("conv", conv).put("clientId", clientId).put("kind", kind).put("text", text)

    private fun flushPending() {
        for (m in db.pending()) send(msgJson(m.conv, m.clientId, m.kind, m.text))
    }

    private fun sendDelivered(conv: Long) {
        val upTo = db.maxIncomingId(conv, me)
        if (upTo > 0) send(JSONObject().put("t", "receipt").put("conv", conv).put("upTo", upTo).put("state", "delivered"))
    }

    fun markRead(conv: Long) = io.execute {
        val upTo = db.maxIncomingId(conv, me)
        if (upTo <= 0) return@execute
        db.markRead(conv, upTo)
        send(JSONObject().put("t", "receipt").put("conv", conv).put("upTo", upTo).put("state", "read"))
        notify("read", conv)
    }

    fun sendTyping(conv: Long) {
        val now = System.currentTimeMillis()
        if (now - lastTypingSent < 3000) return
        lastTypingSent = now
        io.execute { send(JSONObject().put("t", "typing").put("conv", conv)) }
    }

    fun openDm(user: Long, cb: (Long?) -> Unit) = request(JSONObject().put("t", "dm").put("user", user), cb)

    fun createGroup(name: String, members: List<Long>, cb: (Long?) -> Unit) =
        request(JSONObject().put("t", "group").put("name", name).put("members", JSONArray(members)), cb)

    private fun request(o: JSONObject, cb: (Long?) -> Unit) {
        val req = "r" + reqSeq.incrementAndGet()
        pendingReqs[req] = cb
        io.execute { if (!send(o.put("req", req))) pendingReqs.remove(req)?.let { main.post { it(null) } } }
    }

    fun sendCallSignal(o: JSONObject) = io.execute { send(o.put("t", "call")) }

    // ------------------------------------------------------------------ helpers for UI

    fun name(user: Long) = users[user]?.displayName ?: "User $user"

    fun title(c: Conv) = if (c.isGroup) c.name.ifEmpty { "Group" } else name(c.peer(me))

    fun typingText(conv: Long): String? {
        val (user, until) = typing[conv] ?: return null
        if (System.currentTimeMillis() > until) return null
        return "${name(user).substringBefore(' ')} is typing…"
    }

    fun statusFor(c: Conv, m: Msg): Int {
        if (m.from != me || m.status == MsgStatus.PENDING) return m.status
        val others = c.members.filter { it != me }
        return when {
            db.receiptFloor(c.id, others, "read") >= m.id -> MsgStatus.READ
            db.receiptFloor(c.id, others, "delivered") >= m.id -> MsgStatus.DELIVERED
            else -> MsgStatus.SENT
        }
    }

    fun presenceText(user: Long): String = when {
        online[user] == true -> "online"
        (lastSeen[user] ?: 0L) > 0 -> "last seen " + com.callingapp.ui.Fmt.lastSeen(lastSeen[user]!!)
        else -> ""
    }

    companion object { private const val TAG = "Repo" }
}
