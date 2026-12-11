package com.callingapp.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Local SQLite cache so chats open instantly and work offline (Android's built-in SQLite). */
class Db(ctx: Context) : SQLiteOpenHelper(ctx, "callingapp.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT, display TEXT)")
        db.execSQL("CREATE TABLE convs(id INTEGER PRIMARY KEY, kind TEXT, name TEXT, members TEXT, created INTEGER)")
        db.execSQL(
            "CREATE TABLE messages(local_id INTEGER PRIMARY KEY AUTOINCREMENT, id INTEGER, conv INTEGER, sender INTEGER," +
                " client_id TEXT UNIQUE, kind TEXT, text TEXT, ts INTEGER, status INTEGER)",
        )
        db.execSQL("CREATE UNIQUE INDEX msg_id ON messages(id) WHERE id > 0")
        db.execSQL("CREATE INDEX msg_conv ON messages(conv, ts)")
        db.execSQL("CREATE TABLE receipts(conv INTEGER, user INTEGER, state TEXT, up_to INTEGER, PRIMARY KEY(conv, user, state))")
        db.execSQL("CREATE TABLE reads(conv INTEGER PRIMARY KEY, up_to INTEGER)") // what *I* have read
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun clearAll() = writableDatabase.run {
        for (t in listOf("users", "convs", "messages", "receipts", "reads")) delete(t, null, null)
    }

    // ---------------------------------------------------------------- users

    fun putUser(u: UserInfo) {
        writableDatabase.insertWithOnConflict("users", null, ContentValues().apply {
            put("id", u.id); put("username", u.username); put("display", u.displayName)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun users(): Map<Long, UserInfo> = readableDatabase.rawQuery("SELECT id, username, display FROM users", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getLong(0), UserInfo(c.getLong(0), c.getString(1), c.getString(2))) }
    }

    // ---------------------------------------------------------------- conversations

    fun putConv(id: Long, kind: String, name: String, members: List<Long>, created: Long) {
        writableDatabase.insertWithOnConflict("convs", null, ContentValues().apply {
            put("id", id); put("kind", kind); put("name", name); put("members", members.joinToString(",")); put("created", created)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun convs(me: Long): List<Conv> {
        val sql = """
            SELECT c.id, c.kind, c.name, c.members, c.created,
              (SELECT text FROM messages m WHERE m.conv = c.id ORDER BY ts DESC, local_id DESC LIMIT 1),
              (SELECT sender FROM messages m WHERE m.conv = c.id ORDER BY ts DESC, local_id DESC LIMIT 1),
              (SELECT MAX(ts) FROM messages m WHERE m.conv = c.id),
              (SELECT MAX(id) FROM messages m WHERE m.conv = c.id),
              (SELECT COUNT(*) FROM messages m WHERE m.conv = c.id AND m.sender != ? AND m.id > COALESCE((SELECT up_to FROM reads r WHERE r.conv = c.id), 0))
            FROM convs c
        """.trimIndent()
        return readableDatabase.rawQuery(sql, arrayOf(me.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    Conv(
                        id = c.getLong(0), kind = c.getString(1), name = c.getString(2) ?: "",
                        members = c.getString(3).split(",").mapNotNull { it.toLongOrNull() },
                        lastText = c.getString(5), lastFrom = c.getLong(6),
                        lastTs = if (c.isNull(7)) c.getLong(4) else c.getLong(7),
                        lastMsgId = c.getLong(8), unread = c.getInt(9),
                    ),
                )
            }.sortedByDescending { it.lastTs }
        }
    }

    fun conv(me: Long, id: Long): Conv? = convs(me).firstOrNull { it.id == id }

    // ---------------------------------------------------------------- messages

    /** Insert or merge a server message (matching a pending local one by clientId). */
    fun putServerMessage(id: Long, conv: Long, from: Long, clientId: String, kind: String, text: String, ts: Long, status: Int) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("id", id); put("conv", conv); put("sender", from); put("kind", kind); put("text", text); put("ts", ts)
        }
        val updated = if (clientId.isNotEmpty()) db.update("messages", cv.apply { put("status", status) },
            "client_id = ? AND status < ?", arrayOf(clientId, status.toString())) else 0
        if (updated == 0) {
            val exists = db.rawQuery("SELECT 1 FROM messages WHERE id = ? OR (client_id = ? AND client_id != '')",
                arrayOf(id.toString(), clientId)).use { it.moveToFirst() }
            if (!exists) {
                cv.put("client_id", clientId.ifEmpty { "srv-$id" })
                cv.put("status", status)
                db.insert("messages", null, cv)
            }
        }
    }

    fun insertPending(conv: Long, from: Long, clientId: String, kind: String, text: String, ts: Long) {
        writableDatabase.insert("messages", null, ContentValues().apply {
            put("id", 0); put("conv", conv); put("sender", from); put("client_id", clientId)
            put("kind", kind); put("text", text); put("ts", ts); put("status", MsgStatus.PENDING)
        })
    }

    fun markAcked(clientId: String, id: Long) {
        writableDatabase.update("messages", ContentValues().apply { put("id", id); put("status", MsgStatus.SENT) },
            "client_id = ? AND status = ?", arrayOf(clientId, MsgStatus.PENDING.toString()))
    }

    fun pending(): List<Msg> = query("WHERE status = ${MsgStatus.PENDING} ORDER BY local_id", emptyArray())

    fun messages(conv: Long, limit: Int = 500): List<Msg> =
        query("WHERE conv = ? ORDER BY ts DESC, local_id DESC LIMIT $limit", arrayOf(conv.toString())).reversed()

    /** Call log across all chats, newest first. */
    fun calls(limit: Int = 200): List<Msg> = query("WHERE kind = 'call' ORDER BY ts DESC LIMIT $limit", emptyArray())

    private fun query(where: String, args: Array<String>): List<Msg> =
        readableDatabase.rawQuery("SELECT local_id, id, conv, sender, client_id, kind, text, ts, status FROM messages $where", args).use { c ->
            buildList { while (c.moveToNext()) add(row(c)) }
        }

    private fun row(c: Cursor) = Msg(c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3), c.getString(4),
        c.getString(5), c.getString(6), c.getLong(7), c.getInt(8))

    fun maxIncomingId(conv: Long, me: Long): Long = readableDatabase.rawQuery(
        "SELECT COALESCE(MAX(id), 0) FROM messages WHERE conv = ? AND sender != ?", arrayOf(conv.toString(), me.toString()),
    ).use { it.moveToFirst(); it.getLong(0) }

    // ---------------------------------------------------------------- receipts

    fun putReceipt(conv: Long, user: Long, state: String, upTo: Long) {
        val db = writableDatabase
        db.execSQL("INSERT OR IGNORE INTO receipts(conv, user, state, up_to) VALUES(?,?,?,0)", arrayOf<Any>(conv, user, state))
        db.execSQL("UPDATE receipts SET up_to = MAX(up_to, ?) WHERE conv = ? AND user = ? AND state = ?", arrayOf<Any>(upTo, conv, user, state))
        if (state == "read") putReceipt(conv, user, "delivered", upTo)
    }

    /** Highest message id that *every* other member has delivered / read. */
    fun receiptFloor(conv: Long, others: List<Long>, state: String): Long {
        if (others.isEmpty()) return 0
        val map = readableDatabase.rawQuery("SELECT user, up_to FROM receipts WHERE conv = ? AND state = ?",
            arrayOf(conv.toString(), state)).use { c -> buildMap { while (c.moveToNext()) put(c.getLong(0), c.getLong(1)) } }
        return others.minOf { map[it] ?: 0L }
    }

    fun markRead(conv: Long, upTo: Long) {
        val db = writableDatabase
        db.execSQL("INSERT OR IGNORE INTO reads(conv, up_to) VALUES(?, 0)", arrayOf<Any>(conv))
        db.execSQL("UPDATE reads SET up_to = MAX(up_to, ?) WHERE conv = ?", arrayOf<Any>(upTo, conv))
    }
}
