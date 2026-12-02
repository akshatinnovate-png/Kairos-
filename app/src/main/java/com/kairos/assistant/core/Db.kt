package com.kairos.assistant.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

data class NotifRow(val id: Long, val pkg: String, val app: String, val title: String, val text: String, val ts: Long, val cls: String, val hidden: Boolean)
data class Item(val id: Long, val kind: String, val title: String, val subtitle: String, val data: JSONObject, val ts: Long, val expires: Long, val pkg: String, val done: Boolean)
data class VaultRow(val id: Long, val type: String, val title: String, val content: String, val ts: Long, val expiry: Long)
data class RuleRow(val id: Long, val json: JSONObject, val enabled: Boolean)
data class LogRow(val id: Long, val ts: Long, val origin: String, val tool: String, val summary: String, val ok: Boolean)
data class Place(val name: String, val lat: Double, val lng: Double, val radius: Float)
data class Reminder(val id: Long, val at: Long, val text: String)
data class MemoryHit(val src: String, val title: String, val body: String, val ts: Long)

/** Single local SQLite store. Lives in app-private storage; vault payloads are additionally AES-GCM encrypted. */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "kairos.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE notifs(id INTEGER PRIMARY KEY AUTOINCREMENT, nkey TEXT, pkg TEXT, app TEXT, title TEXT, text TEXT, ts INTEGER, cls TEXT, hidden INTEGER DEFAULT 0, hash TEXT UNIQUE)")
        db.execSQL("CREATE INDEX notifs_ts ON notifs(ts)")
        db.execSQL("CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT UNIQUE, kind TEXT, title TEXT, subtitle TEXT, data TEXT, ts INTEGER, expires INTEGER, pkg TEXT, done INTEGER DEFAULT 0)")
        db.execSQL("CREATE INDEX items_kind ON items(kind, ts)")
        db.execSQL("CREATE TABLE vault(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, title TEXT, content TEXT, ts INTEGER, expiry INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE rules(id INTEGER PRIMARY KEY AUTOINCREMENT, json TEXT, enabled INTEGER DEFAULT 1)")
        db.execSQL("CREATE TABLE facts(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, ts INTEGER)")
        db.execSQL("CREATE TABLE log(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, origin TEXT, tool TEXT, summary TEXT, ok INTEGER)")
        db.execSQL("CREATE TABLE places(name TEXT PRIMARY KEY, lat REAL, lng REAL, radius REAL)")
        db.execSQL("CREATE TABLE reminders(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER, text TEXT, done INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE fired(id TEXT PRIMARY KEY, ts INTEGER)")
        db.execSQL("CREATE TABLE indexed(uri TEXT PRIMARY KEY, ts INTEGER)")
        db.execSQL("CREATE VIRTUAL TABLE memory USING fts4(src, title, body, ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    // ───────── notifications ─────────
    fun insertNotif(key: String, pkg: String, app: String, title: String, text: String, ts: Long, cls: String, hidden: Boolean): Long {
        val hash = "$pkg|$title|$text".hashCode().toString() + "|" + (ts / 60000)
        val cv = ContentValues().apply {
            put("nkey", key); put("pkg", pkg); put("app", app); put("title", title); put("text", text)
            put("ts", ts); put("cls", cls); put("hidden", if (hidden) 1 else 0); put("hash", hash)
        }
        val id = writableDatabase.insertWithOnConflict("notifs", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (id > 0) addMemory("notification:$app", title, text, ts)
        return id
    }

    fun notifs(cls: String? = null, pkgLike: String? = null, limit: Int = 100, sinceTs: Long = 0): List<NotifRow> {
        val where = mutableListOf("ts >= ?"); val args = mutableListOf(sinceTs.toString())
        if (cls != null) { where += "cls = ?"; args += cls }
        if (pkgLike != null) { where += "(pkg LIKE ? OR app LIKE ?)"; args += "%$pkgLike%"; args += "%$pkgLike%" }
        return readableDatabase.query("notifs", null, where.joinToString(" AND "), args.toTypedArray(), null, null, "ts DESC", limit.toString())
            .use { c -> c.map { NotifRow(it.l("id"), it.s("pkg"), it.s("app"), it.s("title"), it.s("text"), it.l("ts"), it.s("cls"), it.l("hidden") == 1L) } }
    }

    fun deleteOldNotifs(beforeTs: Long) { writableDatabase.delete("notifs", "ts < ?", arrayOf(beforeTs.toString())) }

    // ───────── items (otp, delivery, bill, flight, txn, scam) ─────────
    fun upsertItem(uid: String, kind: String, title: String, subtitle: String, data: JSONObject, ts: Long, expires: Long, pkg: String) {
        val cv = ContentValues().apply {
            put("uid", uid); put("kind", kind); put("title", title); put("subtitle", subtitle)
            put("data", data.toString()); put("ts", ts); put("expires", expires); put("pkg", pkg)
        }
        val db = writableDatabase
        if (db.update("items", cv, "uid = ?", arrayOf(uid)) == 0) db.insert("items", null, cv)
    }

    fun items(kind: String? = null, limit: Int = 100, activeOnly: Boolean = false): List<Item> {
        val where = mutableListOf<String>(); val args = mutableListOf<String>()
        if (kind != null) { where += "kind = ?"; args += kind }
        if (activeOnly) { where += "(expires = 0 OR expires > ?) AND done = 0"; args += System.currentTimeMillis().toString() }
        return readableDatabase.query("items", null, where.joinToString(" AND ").ifEmpty { null }, args.toTypedArray().ifEmpty { null }, null, null, "ts DESC", limit.toString())
            .use { c -> c.map { Item(it.l("id"), it.s("kind"), it.s("title"), it.s("subtitle"), runCatching { JSONObject(it.s("data")) }.getOrDefault(JSONObject()), it.l("ts"), it.l("expires"), it.s("pkg"), it.l("done") == 1L) } }
    }

    fun markItemDone(id: Long) { writableDatabase.execSQL("UPDATE items SET done = 1 WHERE id = ?", arrayOf(id)) }

    // ───────── vault (encrypted) ─────────
    fun addVault(type: String, title: String, content: String, expiry: Long = 0): Long {
        val cv = ContentValues().apply {
            put("type", type); put("title", title); put("content", Crypto.encrypt(content))
            put("ts", System.currentTimeMillis()); put("expiry", expiry)
        }
        return writableDatabase.insert("vault", null, cv)
    }

    fun vault(type: String? = null): List<VaultRow> =
        readableDatabase.query("vault", null, type?.let { "type = ?" }, type?.let { arrayOf(it) }, null, null, "ts DESC")
            .use { c -> c.map { VaultRow(it.l("id"), it.s("type"), it.s("title"), Crypto.decrypt(it.s("content")), it.l("ts"), it.l("expiry")) } }

    fun deleteVault(id: Long) { writableDatabase.delete("vault", "id = ?", arrayOf(id.toString())) }

    // ───────── rules ─────────
    fun addRule(json: JSONObject): Long = writableDatabase.insert("rules", null, ContentValues().apply { put("json", json.toString()); put("enabled", 1) })
    fun rules(): List<RuleRow> = readableDatabase.query("rules", null, null, null, null, null, "id DESC")
        .use { c -> c.map { RuleRow(it.l("id"), runCatching { JSONObject(it.s("json")) }.getOrDefault(JSONObject()), it.l("enabled") == 1L) } }
    fun rule(id: Long): RuleRow? = rules().firstOrNull { it.id == id }
    fun setRuleEnabled(id: Long, on: Boolean) { writableDatabase.execSQL("UPDATE rules SET enabled = ? WHERE id = ?", arrayOf(if (on) 1 else 0, id)) }
    fun deleteRule(id: Long) { writableDatabase.delete("rules", "id = ?", arrayOf(id.toString())) }

    // ───────── facts (long-term memory about the user) ─────────
    fun addFact(text: String) { writableDatabase.insert("facts", null, ContentValues().apply { put("text", text); put("ts", System.currentTimeMillis()) }) }
    fun facts(): List<Pair<Long, String>> = readableDatabase.query("facts", null, null, null, null, null, "id ASC")
        .use { c -> c.map { it.l("id") to it.s("text") } }
    fun deleteFact(id: Long) { writableDatabase.delete("facts", "id = ?", arrayOf(id.toString())) }

    // ───────── activity log ─────────
    fun log(origin: String, tool: String, summary: String, ok: Boolean) {
        writableDatabase.insert("log", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("origin", origin); put("tool", tool); put("summary", summary.take(500)); put("ok", if (ok) 1 else 0)
        })
    }
    fun logs(limit: Int = 200): List<LogRow> = readableDatabase.query("log", null, null, null, null, null, "id DESC", limit.toString())
        .use { c -> c.map { LogRow(it.l("id"), it.l("ts"), it.s("origin"), it.s("tool"), it.s("summary"), it.l("ok") == 1L) } }

    // ───────── places ─────────
    fun savePlace(p: Place) { writableDatabase.insertWithOnConflict("places", null, ContentValues().apply { put("name", p.name.lowercase()); put("lat", p.lat); put("lng", p.lng); put("radius", p.radius) }, SQLiteDatabase.CONFLICT_REPLACE) }
    fun place(name: String): Place? = places().firstOrNull { it.name == name.lowercase().trim() }
    fun places(): List<Place> = readableDatabase.query("places", null, null, null, null, null, null)
        .use { c -> c.map { Place(it.s("name"), it.getDouble(it.getColumnIndexOrThrow("lat")), it.getDouble(it.getColumnIndexOrThrow("lng")), it.getFloat(it.getColumnIndexOrThrow("radius"))) } }

    // ───────── reminders ─────────
    fun addReminder(at: Long, text: String): Long = writableDatabase.insert("reminders", null, ContentValues().apply { put("at", at); put("text", text) })
    fun pendingReminders(): List<Reminder> = readableDatabase.query("reminders", null, "done = 0", null, null, null, "at ASC")
        .use { c -> c.map { Reminder(it.l("id"), it.l("at"), it.s("text")) } }
    fun reminder(id: Long): Reminder? = pendingReminders().firstOrNull { it.id == id }
    fun completeReminder(id: Long) { writableDatabase.execSQL("UPDATE reminders SET done = 1 WHERE id = ?", arrayOf(id)) }

    // ───────── fired-once markers (moments, briefs) ─────────
    fun firedOnce(id: String): Boolean {
        val r = writableDatabase.insertWithOnConflict("fired", null, ContentValues().apply { put("id", id); put("ts", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_IGNORE)
        return r != -1L
    }

    // ───────── indexing markers ─────────
    fun isIndexed(uri: String): Boolean = readableDatabase.rawQuery("SELECT 1 FROM indexed WHERE uri = ?", arrayOf(uri)).use { it.moveToFirst() }
    fun markIndexed(uri: String) { writableDatabase.insertWithOnConflict("indexed", null, ContentValues().apply { put("uri", uri); put("ts", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_IGNORE) }

    // ───────── full-text memory ─────────
    fun addMemory(src: String, title: String, body: String, ts: Long) {
        if (title.isBlank() && body.isBlank()) return
        writableDatabase.insert("memory", null, ContentValues().apply { put("src", src); put("title", title); put("body", body); put("ts", ts.toString()) })
    }

    fun searchMemory(query: String, limit: Int = 25): List<MemoryHit> {
        val terms = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 && it !in STOP }.distinct().take(8)
        if (terms.isEmpty()) return emptyList()
        val match = terms.joinToString(" OR ") { "$it*" }
        return try {
            readableDatabase.rawQuery("SELECT src, title, body, ts FROM memory WHERE memory MATCH ? LIMIT 200", arrayOf(match)).use { c ->
                c.map { MemoryHit(it.getString(0) ?: "", it.getString(1) ?: "", it.getString(2) ?: "", it.getString(3)?.toLongOrNull() ?: 0) }
            }.sortedWith(compareByDescending<MemoryHit> { h -> terms.count { t -> (h.title + " " + h.body).lowercase().contains(t) } }.thenByDescending { it.ts })
                .take(limit)
        } catch (_: Exception) { emptyList() }
    }

    fun pruneMemory(beforeTs: Long) {
        writableDatabase.execSQL("DELETE FROM memory WHERE src LIKE 'notification:%' AND CAST(ts AS INTEGER) < ?", arrayOf(beforeTs))
    }

    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context): Db = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
        private val STOP = setOf("the", "a", "an", "and", "or", "of", "to", "in", "on", "for", "is", "was", "what", "my", "me", "that", "with", "from", "show", "find", "where", "when", "did", "send", "sent")
    }
}

private fun Cursor.s(col: String): String = getString(getColumnIndexOrThrow(col)) ?: ""
private fun Cursor.l(col: String): Long = getLong(getColumnIndexOrThrow(col))
private inline fun <T> Cursor.map(f: (Cursor) -> T): List<T> { val out = ArrayList<T>(); while (moveToNext()) out += f(this); return out }
