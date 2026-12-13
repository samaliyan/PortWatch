package com.samaliyan.portwatch

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Event(
    val time: Long,
    val serverId: String,
    val serverName: String,
    val target: String,
    val ok: Boolean,
    val detail: String,
)

/** Response time and uptime of one check over a stretch of time. */
data class Bucket(val start: Long, val checks: Int, val ups: Int, val avgMs: Long?) {
    val downs get() = checks - ups
}

/**
 * Stores every up/down change (newest 5000), every check result for 48 hours (charts),
 * and hourly totals for 90 days (uptime and longer charts).
 */
class HistoryDb private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "history.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE events (_id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, " +
                "server_id TEXT NOT NULL, server_name TEXT NOT NULL, target TEXT NOT NULL, " +
                "ok INTEGER NOT NULL, detail TEXT NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_events_ts ON events(ts)")
        createStats(db)
    }

    private fun createStats(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS samples (ts INTEGER NOT NULL, server_id TEXT NOT NULL, " +
                "target TEXT NOT NULL, ok INTEGER NOT NULL, ms INTEGER)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_samples ON samples(server_id, target, ts)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_samples_ts ON samples(ts)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS hourly (hour INTEGER NOT NULL, server_id TEXT NOT NULL, target TEXT NOT NULL, " +
                "n INTEGER NOT NULL, ups INTEGER NOT NULL, ms_sum INTEGER NOT NULL, ms_n INTEGER NOT NULL, " +
                "PRIMARY KEY (hour, server_id, target))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Step by step from each older version. 1 → 2: response time and uptime tables.
        if (oldVersion < 2) createStats(db)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Installing an older app over a newer schema: start over instead of crashing.
        db.execSQL("DROP TABLE IF EXISTS events")
        db.execSQL("DROP TABLE IF EXISTS samples")
        db.execSQL("DROP TABLE IF EXISTS hourly")
        onCreate(db)
    }

    private var lastPrune = 0L

    /** Records one round of results (skipped ones are not real results and are left out). */
    @Synchronized
    fun addSamples(results: List<CheckResult>) {
        val list = results.filter { !it.skipped }
        if (list.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in list) {
                val ms = if (r.ok) r.ms else null
                db.insert("samples", null, ContentValues().apply {
                    put("ts", r.time)
                    put("server_id", r.serverId)
                    put("target", r.target.code)
                    put("ok", if (r.ok) 1 else 0)
                    if (ms != null) put("ms", ms) else putNull("ms")
                })
                val hour = r.time / HOUR * HOUR
                val args = arrayOf<Any>(if (r.ok) 1 else 0, ms ?: 0, if (ms != null) 1 else 0, hour, r.serverId, r.target.code)
                db.execSQL(
                    "UPDATE hourly SET n = n + 1, ups = ups + ?, ms_sum = ms_sum + ?, ms_n = ms_n + ? " +
                        "WHERE hour = ? AND server_id = ? AND target = ?", args
                )
                if (changes(db) == 0L) {
                    db.insert("hourly", null, ContentValues().apply {
                        put("hour", hour)
                        put("server_id", r.serverId)
                        put("target", r.target.code)
                        put("n", 1)
                        put("ups", if (r.ok) 1 else 0)
                        put("ms_sum", ms ?: 0)
                        put("ms_n", if (ms != null) 1 else 0)
                    })
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastPrune > HOUR) {
                lastPrune = now
                db.delete("samples", "ts < ?", arrayOf((now - RAW_KEEP).toString()))
                db.delete("hourly", "hour < ?", arrayOf((now - HOURLY_KEEP).toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun changes(db: SQLiteDatabase): Long =
        db.rawQuery("SELECT changes()", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    /** Checks done and checks up since [since], per check code of a server. */
    @Synchronized
    fun uptime(serverId: String, since: Long): Map<String, Pair<Int, Int>> {
        val out = HashMap<String, Pair<Int, Int>>()
        readableDatabase.rawQuery(
            "SELECT target, SUM(ups), SUM(n) FROM hourly WHERE server_id = ? AND hour >= ? GROUP BY target",
            arrayOf(serverId, (since / HOUR * HOUR).toString())
        ).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getInt(1) to c.getInt(2)
        }
        return out
    }

    /**
     * Response time and failures of one check since [since], in buckets of [bucketMs].
     * Recent ranges use every result; longer ranges use the hourly totals.
     */
    @Synchronized
    fun series(serverId: String, code: String, since: Long, bucketMs: Long): List<Bucket> {
        val out = ArrayList<Bucket>()
        val raw = System.currentTimeMillis() - since <= RAW_KEEP
        val sql = if (raw) {
            "SELECT (ts / $bucketMs) * $bucketMs AS b, COUNT(*), SUM(ok), SUM(COALESCE(ms, 0)), " +
                "SUM(CASE WHEN ms IS NULL THEN 0 ELSE 1 END) FROM samples " +
                "WHERE server_id = ? AND target = ? AND ts >= ? GROUP BY b ORDER BY b"
        } else {
            "SELECT (hour / $bucketMs) * $bucketMs AS b, SUM(n), SUM(ups), SUM(ms_sum), SUM(ms_n) FROM hourly " +
                "WHERE server_id = ? AND target = ? AND hour >= ? GROUP BY b ORDER BY b"
        }
        readableDatabase.rawQuery(sql, arrayOf(serverId, code, since.toString())).use { c ->
            while (c.moveToNext()) {
                val msN = c.getLong(4)
                out += Bucket(c.getLong(0), c.getInt(1), c.getInt(2), if (msN > 0) c.getLong(3) / msN else null)
            }
        }
        return out
    }

    /** Drops response times and uptime of a deleted server. Its up/down history stays. */
    @Synchronized
    fun deleteStats(serverId: String) {
        val db = writableDatabase
        db.delete("samples", "server_id = ?", arrayOf(serverId))
        db.delete("hourly", "server_id = ?", arrayOf(serverId))
    }

    @Synchronized
    fun add(r: CheckResult) {
        val db = writableDatabase
        db.insert("events", null, ContentValues().apply {
            put("ts", r.time)
            put("server_id", r.serverId)
            put("server_name", r.serverName)
            put("target", r.target.label)
            put("ok", if (r.ok) 1 else 0)
            put("detail", r.detail)
        })
        db.execSQL("DELETE FROM events WHERE _id <= (SELECT MAX(_id) FROM events) - 5000")
    }

    /** Newest first. Call from a background thread. */
    @Synchronized
    fun list(limit: Int = 2000, serverId: String? = null): List<Event> {
        val out = ArrayList<Event>()
        val where = if (serverId != null) "WHERE server_id = ?" else ""
        readableDatabase.rawQuery(
            "SELECT ts, server_id, server_name, target, ok, detail FROM events $where ORDER BY ts DESC, _id DESC LIMIT $limit",
            if (serverId != null) arrayOf(serverId) else null
        ).use { c ->
            while (c.moveToNext()) {
                out += Event(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) == 1, c.getString(5))
            }
        }
        return out
    }

    @Synchronized
    fun clear() {
        val db = writableDatabase
        db.delete("events", null, null)
        db.delete("samples", null, null)
        db.delete("hourly", null, null)
    }

    companion object {
        const val HOUR = 3_600_000L
        const val RAW_KEEP = 48 * HOUR
        const val HOURLY_KEEP = 90 * 24 * HOUR

        @Volatile private var instance: HistoryDb? = null
        fun get(ctx: Context): HistoryDb =
            instance ?: synchronized(this) {
                instance ?: HistoryDb(ctx.applicationContext).also { instance = it }
            }
    }
}
