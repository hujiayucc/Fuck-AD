package com.hujiayucc.hook.autoskip

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.hujiayucc.hook.author.access.DeviceAccess
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** One policy writer in :autoskip. A permission dialog must never delay a local stop. */
internal object AutoSkipKeepAliveCoordinator {
    private val policy = Executors.newSingleThreadExecutor()
    private val commands = Executors.newSingleThreadExecutor()
    private val sequence = AtomicLong()
    private val main = Handler(Looper.getMainLooper())
    @Volatile var busy = false
        private set
    @Volatile var writeFailed = false
        private set

    fun publishAndWait(context: Context): Boolean = runCatching {
        policy.submit<Boolean> { update(context.applicationContext) }.get(4, java.util.concurrent.TimeUnit.SECONDS)
    }.getOrDefault(false)

    fun probe(context: Context, result: (Boolean) -> Unit) {
        policy.execute {
            val active = runCatching { AutoSkipDaemonManager.verifiedRunning(context) }.getOrDefault(false)
            main.post { result(active) }
        }
    }

    fun sync(context: Context) {
        val app = context.applicationContext
        policy.execute { update(app) }
    }

    private fun update(app: Context): Boolean {
        writeFailed = !runCatching { AutoSkipDaemonManager.writeConfig(app) }.getOrDefault(false)
        main.post { AutoSkipAccessibilityService.refreshConnectedNotification() }
        return !writeFailed
    }

    // Called only from an explicit user action. The work survives activity recreation.
    fun request(context: Context, enable: Boolean) = submit(context, enable) { app ->
        val lease = AccessibilitySettingsLease.acquire(app, "daemon_maintenance") ?: return@submit false
        try {
            if (enable) AutoSkipDaemonManager.installOrUpdate(app).success
            else AutoSkipDaemonManager.stopAndUninstall(app).success
        } finally { lease.close() }
    }

    @Synchronized internal fun submit(context: Context, enable: Boolean, operation: (Context) -> Boolean) {
        if (enable && (!DeviceAccess.allowed || !AutoSkipDaemonManager.primaryUser())) return
        val app = context.applicationContext
        val id = sequence.incrementAndGet()
        busy = true
        policy.execute {
            if (id != sequence.get()) return@execute
            val previous = AutoSkipSettings.daemonKeepAliveEnabled(app)
            val saved = runCatching { AutoSkipSettings.setDaemonKeepAliveEnabled(app, enable) }.getOrDefault(false)
            val marked = runCatching {
                app.featurePrefs().edit().putBoolean("daemonCleanup", !enable)
                    .putBoolean("daemonError", false).putBoolean("daemonInstalling", enable)
                    .remove("verifiedDaemon").remove("verifiedRevision").commit()
            }.getOrDefault(false)
            val written = update(app)
            if (enable && (!saved || !marked || !written || !DeviceAccess.allowed)) {
                complete(id, app, enable, previous, false)
                return@execute
            }
            commands.execute command@{
                if (id != sequence.get()) return@command
                val success = runCatching { (!enable || DeviceAccess.allowed) && operation(app) }
                    .getOrDefault(false)
                policy.execute { complete(id, app, enable, previous, success && saved && marked && written) }
            }
        }
    }

    private fun complete(id: Long, app: Context, enable: Boolean, previous: Boolean, result: Boolean) {
        if (id != sequence.get()) return
        val success = result && (!enable || DeviceAccess.allowed)
        if (enable && !success && !previous) AutoSkipSettings.setDaemonKeepAliveEnabled(app, false)
        val marked = runCatching {
            app.featurePrefs().edit().putBoolean("daemonCleanup", !enable && !success)
                .putBoolean("daemonInstalling", false)
                .putInt("verifiedDaemon", if (enable && success) AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION else 0)
                .putInt("verifiedRevision", if (enable && success) AutoSkipDaemonManager.SCRIPT_REVISION else 0)
                .putBoolean("daemonError", !success).commit()
        }.getOrDefault(false)
        if (!update(app) || !marked) writeFailed = true
        DaemonDiagnostics.record(app, when {
            writeFailed -> "config_missing"
            !success -> if (enable) "install_failed" else "cleanup_failed"
            enable -> "installed"
            else -> "cleaned"
        })
        synchronized(this) {
            if (id == sequence.get()) busy = false
        }
    }
}
