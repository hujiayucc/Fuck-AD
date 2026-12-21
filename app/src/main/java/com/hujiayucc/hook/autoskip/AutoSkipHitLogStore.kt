package com.hujiayucc.hook.autoskip

import androidx.core.content.edit
import android.content.Context
import android.util.Log
import androidx.room.Room
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.ui.dashboard.SessionProvider
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun verificationKind(message: String): String = when (message) {
    "ok; verified: target disappeared" -> "confirmed"
    "ok; verified: target still visible" -> "failed"
    "ok; verified: window changed" -> "changed"
    else -> if (message.startsWith("ok")) "unverified" else "failed"
}

internal fun Context.featurePrefs() = getSharedPreferences("skip_features", Context.MODE_PRIVATE)

internal object AutoSkipHitLogStore {
    private val writer = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue(512),
        ThreadPoolExecutor.DiscardPolicy())
    private var database: ActivityLedger? = null
    @Volatile private var epoch = 0L

    @Synchronized private fun db(context: Context): ActivityLedger {
        val app = context.applicationContext
        val db = database ?: Room.databaseBuilder(app, ActivityLedger::class.java, "skip_activity.db")
            .build().also { database = it }
        val preferences = app.featurePrefs()
        if (!preferences.getBoolean("legacyImported", false)) {
            val raw = Data.legacyLocal(app).getString(Data.LEGACY_HITS, null)
            if (raw != null) {
                val records = runCatching { JSONArray(raw) }.getOrNull()
                db.runInTransaction {
                    if (preferences.getBoolean("logs", true) && records != null) {
                        for (i in 0 until records.length()) {
                            val hit = records.optJSONObject(i)?.let(AutoSkipHitLog::fromJson) ?: continue
                            db.queries().add(row(hit, "legacy-$i"))
                        }
                    }
                }
                SessionProvider.clearLegacyHits(app)
            }
            preferences.edit { putBoolean("legacyImported", true) }
        }
        return db
    }

    private fun row(hit: AutoSkipHitLog, id: String) = ActivityLedger.Event().apply {
        key = id
        time = hit.time
        body = hit.toJson().toString()
    }

    private fun cutoff(context: Context) = System.currentTimeMillis() -
        context.featurePrefs().getInt("days", 7).coerceIn(1, 90) * 86400000L

    fun hitLogs(context: Context): List<AutoSkipHitLog> {
        val queries = db(context).queries()
        val since = cutoff(context)
        queries.purge(since)
        return queries.recent(since, 2000).mapNotNull {
            runCatching { AutoSkipHitLog.fromJson(JSONObject(it)) }.getOrNull()
        }
    }

    fun recordHit(context: Context, log: AutoSkipHitLog) = submit(context, log.packageName, log)
    fun module(context: Context, pkg: String) = submit(context, pkg, null)

    private fun submit(context: Context, pkg: String, hit: AutoSkipHitLog?) {
        val app = context.applicationContext
        val ticket = epoch
        val now = LocalDate.now().toEpochDay()
        writer.execute {
            runCatching {
                if (ticket != epoch) return@execute
                val prefs = app.featurePrefs()
                val details = hit != null && prefs.getBoolean("logs", true)
                val count = prefs.getBoolean("stats", true) &&
                    (hit == null || verificationKind(hit.result) == "confirmed")
                if (!details && !count) return@execute
                val db = db(app)
                db.runInTransaction {
                    if (ticket != epoch) return@runInTransaction
                    val queries = db.queries()
                    if (details) {
                        queries.purge(cutoff(app))
                        queries.add(row(hit, UUID.randomUUID().toString()))
                    }
                    if (count) {
                        val day = ActivityLedger.Day().apply {
                            this.day = now
                            this.app = pkg
                            kind = if (hit == null) 1 else 0
                        }
                        queries.seed(day)
                        queries.increment(now, pkg, day.kind)
                    }
                }
            }.onFailure { Log.w("ActivityLedger", "Unable to save event: " + it.javaClass.simpleName) }
        }
    }

    fun purge(context: Context) = db(context).queries().purge(cutoff(context))

    fun clearHitLogs(context: Context) = clear(context, false)
    fun clear(context: Context, all: Boolean) {
        epoch++
        check(context.featurePrefs().edit().putBoolean("legacyImported", true).commit())
        SessionProvider.clearLegacyHits(context)
        val db = db(context)
        db.runInTransaction {
            db.queries().clearLogs()
            if (all) db.queries().clearCounts()
        }
    }

    fun summary(context: Context): JSONObject {
        val q = db(context).queries()
        val today = LocalDate.now().toEpochDay()
        val series = q.series(today - 6).associateBy { it.kind to it.day }
        fun week(kind: Int) = JSONArray((today - 6..today).map { series[kind to it]?.count ?: 0L })
        fun top(kind: Int) = JSONArray(q.ranking(today - 6, kind).map {
            JSONObject().put("packageName", it.app).put("count", it.count)
        })
        val module = q.total(1)
        val formatter = HitLogFormatter(context)
        val recent = q.recent(cutoff(context), 5).mapNotNull { raw ->
            val record = JSONObject(raw)
            val hit = AutoSkipHitLog.fromJson(record) ?: return@mapNotNull null
            val entry = formatter.entry(hit)
            record.put("displayLine", entry.line).put("displayTime", entry.clock)
                .put("displayApp", entry.app).put("displayTitle", entry.title)
        }
        return JSONObject()
            .put("today", week(0).getLong(6)).put("week", week(0)).put("total", q.total(0))
            .put("moduleToday", week(1).getLong(6)).put("moduleWeek", week(1))
            .put("moduleTotal", module).put("moduleAvailable", module > 0)
            .put("ranking", top(0)).put("moduleRanking", top(1))
            .put("statsEnabled", context.featurePrefs().getBoolean("stats", true))
            .put("recent", JSONArray(recent))
    }
}
