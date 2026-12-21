package com.hujiayucc.hook.autoskip

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.widget.LinearLayout
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.dashboard.caption
import com.hujiayucc.hook.ui.dashboard.dashboardButton
import com.hujiayucc.hook.ui.dashboard.panel
import com.hujiayucc.hook.ui.dashboard.profileDivider
import com.hujiayucc.hook.ui.dashboard.dp
import com.hujiayucc.hook.ui.dashboard.text
import java.io.RandomAccessFile
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject

internal data class DaemonReport(
    val label: Int,
    val summary: String,
    val details: String,
    val cleanup: Boolean,
    val requested: Boolean,
    val marker: String? = null,
    val serviceAlert: Int? = null
) {
    val alert get() = serviceAlert != null || label in setOf(
        R.string.watch_manual, R.string.watch_monitor, R.string.watch_upgrade, R.string.watch_stale,
        R.string.watch_interrupted, R.string.watch_failed, R.string.watch_unverified,
        R.string.watch_cleanup_pending, R.string.watch_limited, R.string.watch_write_failed)
}

internal object DaemonDiagnostics {
    private val manager = AutoSkipDaemonManager
    private val events = mapOf(
        "manual_check" to R.string.watch_manual, "engine_ready" to R.string.watch_ready,
        "engine_retry" to R.string.watch_retry, "engine_failed" to R.string.watch_engine_failed,
        "authorization" to R.string.watch_grant, "inactive" to R.string.watch_inactive,
        "pause_manual" to R.string.watch_paused, "pause_timed" to R.string.watch_paused,
        "unbind" to R.string.watch_unbound, "destroy" to R.string.watch_unbound,
        "foreground" to R.string.watch_foreground, "fallback" to R.string.watch_fallback,
        "battery" to R.string.watch_battery, "installed" to R.string.watch_installed,
        "install_failed" to R.string.watch_failed, "cleanup_failed" to R.string.watch_cleanup_pending,
        "cleaned" to R.string.watch_cleaned,
        "starting" to R.string.watch_waiting, "startup_grace" to R.string.watch_waiting,
        "disabled" to R.string.watch_off, "config_missing" to R.string.watch_write_failed,
        "disabled_by_user" to R.string.watch_disabled, "healthy" to R.string.watch_healthy,
        "unknown" to R.string.watch_unknown, "interrupted" to R.string.watch_interrupted,
        "recovery_backoff" to R.string.watch_backoff, "recovery_limited" to R.string.watch_limited,
        "recovery_started" to R.string.watch_rebind, "recovery_cancelled" to R.string.watch_cancelled,
        "rebind_failed" to R.string.watch_unverified, "rebind_unverified" to R.string.watch_unverified,
        "rebind_verified" to R.string.watch_verified, "rebind_skipped_healthy" to R.string.watch_healthy,
        "rebind_deferred_lock" to R.string.watch_locked, "rebind_suppressed_client" to R.string.watch_locked
    )

    internal fun validGrant(grant: JSONObject?, boot: Int, now: Long, elapsed: Long): Boolean {
        if (boot < 0 || grant?.optInt("schema") != manager.CURRENT_STATUS_SCHEMA_VERSION ||
            grant.opt("authorized") != true || grant.optInt("boot", -1) != boot) return false
        val start = grant.optLong("authorizedAt")
        val end = grant.optLong("authorizedUntil")
        val remaining = grant.optLong("elapsedUntil") - elapsed
        return start > 0 && now in start until end && end - start <= manager.MAX_GRANT_MS / 1000 &&
            remaining in 1..manager.MAX_GRANT_MS / 1000
    }

    private fun marker(context: Context): String? = runCatching {
        val file = manager.pendingFile(context)
        if (!file.exists() || file.length() > 256) null else file.readText().trim()
    }.getOrNull()

    fun acknowledge(context: Context, expected: String): Boolean {
        val lease = AccessibilitySettingsLease.acquire(context, "review") ?: return false
        return lease.use { marker(context) == expected && manager.pendingFile(context).delete() }
    }

    fun read(context: Context, live: KeepAliveState? = KeepAliveState.live(context)): DaemonReport {
        val policy = manager.snapshot(manager.configFile(context)) ?: JSONObject()
        val requested = policy.optBoolean("requested", policy.optBoolean("enabled")) == true
        val cleanup = policy.optBoolean("cleanupPending") == true
        val boot = manager.boot(context)
        val now = System.currentTimeMillis() / 1000
        val elapsed = SystemClock.elapsedRealtime()
        val status = manager.readStatus(context)
        val health = AutoSkipHealth.read(context)
        val window = AutoSkipHealth.freshWindow(context)
        val pending = marker(context)
        val inProgress = pending != null && AccessibilitySettingsLease.matchesActive(context, pending)
        val label = when {
            AutoSkipKeepAliveCoordinator.writeFailed -> R.string.watch_write_failed
            AutoSkipKeepAliveCoordinator.busy -> R.string.watch_busy
            inProgress -> R.string.watch_rebind
            pending != null || manager.pendingFile(context).exists() -> R.string.watch_interrupted
            cleanup -> R.string.watch_cleanup_pending
            policy.optBoolean("operationFailed") -> R.string.watch_failed
            !requested -> R.string.watch_off
            !manager.primaryUser() || boot < 0 -> R.string.watch_unsupported
            status != null && (status.schemaVersion != manager.CURRENT_STATUS_SCHEMA_VERSION ||
                status.scriptRevision != manager.SCRIPT_REVISION) -> R.string.watch_upgrade
            policy.optBoolean("manualPause") || policy.optLong("pauseUntil") > now -> R.string.watch_paused
            !policy.optBoolean("verified") -> if (policy.optInt("schema") == manager.CURRENT_STATUS_SCHEMA_VERSION &&
                status?.schemaVersion == manager.CURRENT_STATUS_SCHEMA_VERSION) R.string.watch_monitor else R.string.watch_upgrade
            !policy.optBoolean("active") -> R.string.watch_inactive
            !validGrant(manager.snapshot(manager.grantFile(context)), boot, now, elapsed / 1000) -> R.string.watch_grant
            status == null || !status.isCurrent(boot, elapsed) || status.pid <= 0 -> R.string.watch_stale
            status.lastAction in setOf("healthy", "rebind_verified") &&
                (live?.ready != true || !live.bound || !live.authorized || live.paused || !live.enabled ||
                    !status.connected || !AutoSkipHealth.hasFreshHeartbeat(health, System.currentTimeMillis(), window)) ->
                R.string.watch_unknown
            status.lastAction in setOf("disabled", "interrupted") -> R.string.watch_waiting
            else -> events[status.lastAction] ?: R.string.watch_unknown
        }
        fun time(ms: Long) = if (ms > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
            .format(Date(ms)) else context.getString(R.string.auto_skip_never_updated)
        val summary = context.getString(R.string.watch_title) + " · " + context.getString(label)
        val engine = when {
            live == null -> R.string.watch_no_live
            !live.enabled -> R.string.watch_inactive
            !live.authorized -> R.string.watch_grant
            live.paused -> R.string.watch_paused
            !live.bound -> R.string.watch_unbound
            live.recovering -> R.string.watch_retry
            live.ready -> R.string.watch_ready
            else -> R.string.watch_engine_failed
        }
        val foreground = when {
            live == null || !live.requested || !live.enabled || !live.authorized -> null
            !live.bound && live.battery -> null
            !live.battery -> R.string.watch_battery
            live.hidden -> R.string.watch_hidden
            live.foreground -> R.string.watch_foreground
            live.fallback && live.notifications -> R.string.watch_fallback
            else -> R.string.watch_nofg
        }
        val blocked = live != null && foreground != null && !live.notifications && live.battery
        val alert = when {
            engine in setOf(R.string.watch_unbound, R.string.watch_engine_failed, R.string.watch_retry) -> engine
            engine != R.string.watch_ready -> null
            foreground == R.string.watch_battery -> foreground
            blocked -> R.string.watch_notifications
            foreground == R.string.watch_fallback || foreground == R.string.watch_nofg -> foreground
            else -> null
        }
        val details = buildList {
            add(if (live?.bound == true) context.getString(R.string.watch_bound) + " · " + context.getString(engine)
                else context.getString(engine))
            if (foreground != null) add(context.getString(foreground))
            if (blocked) add(context.getString(R.string.watch_notifications))
            add(summary)
            if (live?.ready == true && (live.requested && live.battery || window == AutoSkipHealth.DAEMON_FRESH_WINDOW_MS))
                add(context.getString(R.string.watch_heartbeat, time(health?.lastHeartbeatAt ?: 0), window / 1000))
            else if (live != null) add(context.getString(R.string.watch_not_needed))
            if (requested && status != null) add(context.getString(R.string.watch_detail, time(status.lastCheckAt),
                status.schemaVersion, status.scriptRevision, status.recoverCount))
        }.joinToString("\n")
        return DaemonReport(label, summary, details, cleanup, requested,
            pending.takeUnless { inProgress }, alert)
    }

    // Never display or copy raw log lines, including those left by older scripts.
    private val record = Regex("""(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) ([a-z_]+)""")
    private val logWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun appLog(context: Context) = java.io.File(context.noBackupFilesDir, "autoskip_service.log")

    fun record(context: Context, event: String) {
        if (event !in events) return
        val app = context.applicationContext
        val now = Date()
        logWriter.execute {
            runCatching {
                val file = appLog(app)
                val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(now)
                val lines = readLines(file).takeLast(99) + "$date $event"
                AutoSkipAtomicFile.writeText(file, lines.joinToString("\n", postfix = "\n"))
            }
        }
    }

    fun clear(context: Context) {
        logWriter.submit {
            for (file in listOf(appLog(context), manager.logFile(context))) check(file.delete() || !file.exists())
        }.get(3, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun readLines(file: java.io.File): List<String> {
        if (!file.exists()) return emptyList()
        val bytes = RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            val count = minOf(64 * 1024L, size).toInt()
            input.seek(size - count)
            ByteArray(count).also(input::readFully)
        }
        return bytes.decodeToString().lineSequence().filter { record.matches(it) }.toList()
    }

    fun logs(context: Context): List<String> {
        val lines = listOf(appLog(context), manager.logFile(context)).flatMap {
            runCatching { readLines(it) }.getOrDefault(emptyList())
        }
        return lines.sortedBy { it.take(19) }.mapNotNull { line ->
            val match = record.matchEntire(line) ?: return@mapNotNull null
            val label = events[match.groupValues[2]] ?: return@mapNotNull null
            match.groupValues[1] + "  ·  " + context.getString(label)
        }.takeLast(100).asReversed()
    }
}

internal fun ControlCenterActivity.renderDaemonLogs(body: LinearLayout) {
    work({ DaemonDiagnostics.logs(this) }) { records ->
        val host = this
        body.panel {
            addView(host.caption(getString(R.string.watch_hint)))
            fun button(title: Int, icon: Int, click: () -> Unit) {
                addView(host.dashboardButton(getString(title), icon, onClick = click), -1, -2)
            }
            button(R.string.dashboard_refresh, R.drawable.dashboard_ic_refresh, host::refresh)
            if (records.isNotEmpty()) {
                button(R.string.watch_copy, R.drawable.dashboard_ic_logs) {
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                        ClipData.newPlainText(getString(R.string.watch_logs), records.joinToString("\n")))
                }
                button(R.string.auto_skip_clear_logs, android.R.drawable.ic_menu_delete) {
                    confirm(getString(R.string.watch_clear)) {
                        work({
                            DaemonDiagnostics.clear(host)
                        }) { refresh() }
                    }
                }
            }
        }
        body.panel {
            if (records.isEmpty()) text(getString(R.string.watch_empty))
            records.forEachIndexed { index, event ->
                if (index > 0) profileDivider(0)
                text(event.substringAfter("  ·  ")).setPadding(0, host.dp(10), 0, host.dp(2))
                addView(host.caption(event.take(19)).apply { setPadding(0, 0, 0, host.dp(10)) })
            }
        }
    }
}
