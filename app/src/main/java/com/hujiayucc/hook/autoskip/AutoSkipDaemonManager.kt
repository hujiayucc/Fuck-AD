package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.hujiayucc.hook.R
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject

object AutoSkipDaemonManager {
    private const val DAEMON_SCRIPT_PATH = "/data/adb/service.d/fkad-daemon"
    private const val LEGACY_DAEMON_SCRIPT_PATH = "/data/adb/service.d/fuckad_autoskip_watchdog.sh"
    private const val LOCAL_SCRIPT_FILE = "fkad-daemon"
    private const val CONFIG_FILE = "autoskip_daemon_config.json"
    private const val LOG_FILE = "autoskip_watchdog.log"
    private const val STATUS_FILE = "autoskip_watchdog_status.json"
    private const val COMMAND_TIMEOUT_SECONDS = 10L
    private const val STARTUP_VERIFICATION_TIMEOUT_MS = 5_000L
    private const val STARTUP_VERIFICATION_POLL_MS = 250L

    internal const val STATUS_STALE_AFTER_MS = 90_000L
    internal const val AUTO_REPAIR_COOLDOWN_MS = 15 * 60_000L
    internal const val CURRENT_STATUS_SCHEMA_VERSION = 7

    fun configFile(context: Context): File {
        return File(context.applicationContext.noBackupFilesDir, CONFIG_FILE)
    }

    fun logFile(context: Context): File {
        return File(context.applicationContext.noBackupFilesDir, LOG_FILE)
    }

    fun statusFile(context: Context): File {
        return File(context.applicationContext.noBackupFilesDir, STATUS_FILE)
    }

    internal const val SCRIPT_REVISION = 1
    internal const val MAX_GRANT_MS = 7 * 86_400_000L
    internal fun grantFile(context: Context) = File(context.noBackupFilesDir, "autoskip_daemon_grant.json")
    internal fun pendingFile(context: Context) = File(context.noBackupFilesDir, "autoskip_rebind.pending")
    internal fun primaryUser() = android.os.Process.myUserHandle() == android.os.UserHandle.getUserHandleForUid(0)
    internal fun boot(context: Context) = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    internal fun snapshot(file: File): JSONObject? = runCatching {
        require(file.length() in 1..16384)
        JSONObject(file.readText())
    }.getOrNull()

    // AtomicFile.finishWrite can log a rename failure without throwing. Check the
    // published bytes and invalidate the previous permission on any failure.
    private fun publish(file: File, json: JSONObject): Boolean = runCatching {
        val value = json.toString()
        if (snapshot(file)?.toString() != value) AutoSkipAtomicFile.writeText(file, value)
        check(file.readText() == value)
        true
    }.getOrElse {
        runCatching { AutoSkipAtomicFile.delete(file) }
        false
    }

    // Only the main process owns the locally verified lease.
    internal fun invalidateGrant(context: Context) =
        publish(grantFile(context), JSONObject().put("authorized", false))

    internal fun currentPolicy(context: Context): Boolean {
        val policy = snapshot(configFile(context)) ?: return false
        return policy.optInt("schema") == CURRENT_STATUS_SCHEMA_VERSION &&
            policy.optInt("revision") == SCRIPT_REVISION &&
            policy.opt("enabled") == false && policy.opt("runAuthorized") == false
    }

    internal fun publishGrant(context: Context): Boolean {
        val grant = DeviceAccess.snapshot()
        val remaining = grant.remaining(SystemClock.elapsedRealtime())
        val boot = boot(context)
        val valid = remaining in 1..MAX_GRANT_MS && boot >= 0 && primaryUser()
        val now = System.currentTimeMillis()
        return publish(grantFile(context), JSONObject().apply {
            put("schema", CURRENT_STATUS_SCHEMA_VERSION)
            put("boot", boot)
            put("authorized", valid)
            if (valid) {
                put("authorizedAt", now / 1000)
                put("authorizedUntil", (now + remaining) / 1000)
                put("elapsedUntil", grant.until / 1000)
            }
        })
    }

    // Policy is owned by :autoskip. Never copy a previous grant into this file.
    internal fun writeConfig(context: Context): Boolean {
        val prefs = context.featurePrefs()
        val requested = AutoSkipSettings.daemonKeepAliveEnabled(context) && !prefs.getBoolean("daemonCleanup", false)
        val pause = prefs.getLong("pause", 0)
        val file = configFile(context)
        val previous = snapshot(file)
        val policy = JSONObject().apply {
            put("schema", CURRENT_STATUS_SCHEMA_VERSION)
            put("revision", SCRIPT_REVISION)
            put("enabled", false)
            put("runAuthorized", false)
            put("requested", requested)
            put("verified", requested && prefs.getInt("verifiedDaemon", 0) == CURRENT_STATUS_SCHEMA_VERSION &&
                prefs.getInt("verifiedRevision", 0) == SCRIPT_REVISION && !prefs.getBoolean("daemonInstalling", false))
            put("active", requested && primaryUser() && AutoSkipSettings.isEnabled(context) && pause != Long.MAX_VALUE)
            put("pauseUntil", if (pause == Long.MAX_VALUE) 0 else (pause.coerceAtLeast(0) + 999) / 1000)
            put("manualPause", pause == Long.MAX_VALUE)
            put("cleanupPending", prefs.getBoolean("daemonCleanup", false))
            put("operationFailed", prefs.getBoolean("daemonError", false))
        }
        val generation = previous?.remove("generation")
        policy.put("generation", if (generation is Number && policy.toString() == previous.toString())
            generation else SystemClock.elapsedRealtimeNanos())
        return publish(file, policy)
    }

    internal fun verifiedRunning(context: Context): Boolean {
        val policy = snapshot(configFile(context)) ?: return false
        val now = System.currentTimeMillis() / 1000
        if (!policy.optBoolean("verified") || !policy.optBoolean("active") ||
            policy.optInt("schema") != CURRENT_STATUS_SCHEMA_VERSION || policy.optInt("revision") != SCRIPT_REVISION ||
            policy.optLong("pauseUntil") > now) return false
        val status = readStatus(context) ?: return false
        val boot = boot(context)
        val elapsed = SystemClock.elapsedRealtime()
        return status.pid > 0 && status.isCurrent(boot, elapsed) &&
            DaemonDiagnostics.validGrant(snapshot(grantFile(context)), boot, now, elapsed / 1000)
    }

    fun readStatus(context: Context): DaemonStatus? {
        return runCatching {
            val file = statusFile(context.applicationContext)
            if (!file.exists()) return null
            val json = snapshot(file) ?: return null
            DaemonStatus(
                processName = json.optString("processName"),
                pid = json.optInt("pid"),
                lastCheckAt = json.optLong("lastCheckAt"),
                lastAction = json.optString("lastAction"),
                serviceEnabled = json.optBoolean("serviceEnabled"),
                connected = json.optBoolean("connected"),
                heartbeatAgeSeconds = json.optLong("heartbeatAgeSeconds", -1L),
                recoverCount = json.optInt("recoverCount"),
                lastRecoverAt = json.optLong("lastRecoverAt"),
                attemptId = json.optString("attemptId"),
                attemptOwner = json.optString("attemptOwner"),
                attemptStartedAt = json.optLong("attemptStartedAt"),
                attemptFinishedAt = json.optLong("attemptFinishedAt"),
                beforeServicePid = json.optInt("beforeServicePid"),
                afterServicePid = json.optInt("afterServicePid"),
                beforeBound = json.optBoolean("beforeBound"),
                afterBound = json.optBoolean("afterBound"),
                beforeBinding = json.optBoolean("beforeBinding"),
                afterBinding = json.optBoolean("afterBinding"),
                beforeCrashed = json.optBoolean("beforeCrashed"),
                afterCrashed = json.optBoolean("afterCrashed"),
                beforeConnectedAt = json.optLong("beforeConnectedAt"),
                afterConnectedAt = json.optLong("afterConnectedAt"),
                beforeHeartbeatAt = json.optLong("beforeHeartbeatAt"),
                afterHeartbeatAt = json.optLong("afterHeartbeatAt"),
                settingsLockOwner = json.optString("settingsLockOwner"),
                settingsLockLeaseUntil = json.optLong("settingsLockLeaseUntil"),
                boot = json.optInt("boot", -1),
                scriptRevision = json.optInt("scriptRevision"),
                elapsed = json.optLong("elapsed", -1),
                reason = json.optString("reason"),
                schemaVersion = json.optInt("schemaVersion", json.optInt("version"))
            )
        }.getOrNull()
    }

    internal fun installOrUpdate(context: Context): DaemonOperationResult {
        if (!DeviceAccess.allowed) return DaemonOperationResult(false, "authorization required")
        val policy = snapshot(configFile(context))
        if (!primaryUser() || boot(context) < 0 || policy?.optBoolean("requested") != true) {
            return DaemonOperationResult(false, "policy unavailable")
        }
        val appContext = context.applicationContext
        val localScript = writeLocalScript(appContext)
            ?: return DaemonOperationResult(false, "script write failed")
        // The permission prompt may outlive the user's request. Recheck after it returns.
        if (pendingFile(appContext).exists()) return DaemonOperationResult(false, "review required")
        val guard = "test \"$(cat ${shellQuote(configFile(context).absolutePath)})\" = ${shellQuote(policy.toString())}"
        val command = listOf(
            guard,
            "mkdir -p /data/adb/service.d",
            "cp ${shellQuote(localScript.absolutePath)} ${shellQuote("$DAEMON_SCRIPT_PATH.tmp")}",
            "chmod 755 ${shellQuote("$DAEMON_SCRIPT_PATH.tmp")}",
            "if [ -f ${shellQuote(LEGACY_DAEMON_SCRIPT_PATH)} ]; then sh ${shellQuote(LEGACY_DAEMON_SCRIPT_PATH)} stop && rm -f ${shellQuote(LEGACY_DAEMON_SCRIPT_PATH)}; fi",
            "if [ -f ${shellQuote(DAEMON_SCRIPT_PATH)} ]; then sh ${shellQuote(DAEMON_SCRIPT_PATH)} stop; fi",
            "test ! -e /data/local/tmp/fkad-daemon.pid",
            "test ! -d /data/local/tmp/fkad-daemon.lock",
            guard,
            "test ! -e ${shellQuote(pendingFile(appContext).absolutePath)}",
            "rm -f ${shellQuote(statusFile(appContext).absolutePath)}",
            "mv -f ${shellQuote("$DAEMON_SCRIPT_PATH.tmp")} ${shellQuote(DAEMON_SCRIPT_PATH)}",
            guard,
            "sh ${shellQuote(DAEMON_SCRIPT_PATH)} start"
        ).joinToString(" && ")
        val commandStartedAt = SystemClock.elapsedRealtime() / 1000
        if (!DeviceAccess.allowed || !runRootCommand(command)) {
            return DaemonOperationResult(false, "root command failed")
        }
        return if (waitForDaemonStartup(appContext, commandStartedAt)) {
            DaemonOperationResult(true, "installed and verified")
        } else {
            DaemonOperationResult(false, "daemon startup verification failed")
        }
    }

    internal fun stopAndUninstall(context: Context): DaemonOperationResult {
        if (!primaryUser() || snapshot(configFile(context))?.optBoolean("requested") == true)
            return DaemonOperationResult(false, "stop not published")
        val command = listOf(
            "if [ -f ${shellQuote(DAEMON_SCRIPT_PATH)} ]; then sh ${shellQuote(DAEMON_SCRIPT_PATH)} stop; fi",
            "if [ -f ${shellQuote(LEGACY_DAEMON_SCRIPT_PATH)} ]; then sh ${shellQuote(LEGACY_DAEMON_SCRIPT_PATH)} stop; fi",
            "test ! -e /data/local/tmp/fkad-daemon.pid",
            "test ! -d /data/local/tmp/fkad-daemon.lock",
            "rm -f ${shellQuote(DAEMON_SCRIPT_PATH)} ${shellQuote(LEGACY_DAEMON_SCRIPT_PATH)} ${shellQuote("$DAEMON_SCRIPT_PATH.tmp")}",
            "test ! -e $DAEMON_SCRIPT_PATH && test ! -e $LEGACY_DAEMON_SCRIPT_PATH && test ! -e /data/local/tmp/fkad-daemon.pid"
        ).joinToString(" && ")
        return if (runRootCommand(command)) {
            statusFile(context).delete()
            DaemonOperationResult(true, "uninstalled")
        } else {
            DaemonOperationResult(false, "root command failed")
        }
    }

    private fun writeLocalScript(context: Context): File? {
        return runCatching {
            val file = File(context.applicationContext.noBackupFilesDir, LOCAL_SCRIPT_FILE)
            file.parentFile?.mkdirs()
            context.resources.openRawResource(R.raw.autoskip_watchdog).use { input ->
                AutoSkipAtomicFile.writeFrom(file, input)
            }
            file.setReadable(true, true)
            file.setExecutable(true, true)
            file
        }.getOrNull()
    }

    private fun waitForDaemonStartup(context: Context, startedAt: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + STARTUP_VERIFICATION_TIMEOUT_MS
        do {
            if (!DeviceAccess.allowed || snapshot(configFile(context))?.optBoolean("requested") != true) return false
            val status = readStatus(context)
            if (status != null && status.pid > 0 && status.elapsed >= startedAt &&
                status.isCurrent(boot(context), SystemClock.elapsedRealtime()) && daemonProcessRunning(status.pid)) {
                return true
            }
            try {
                Thread.sleep(STARTUP_VERIFICATION_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun daemonProcessRunning(pid: Int): Boolean {
        if (pid <= 0) return false
        val command = "test -r /proc/$pid/cmdline && " +
            "tr '\\000' ' ' < /proc/$pid/cmdline | grep -Fq ${shellQuote("$DAEMON_SCRIPT_PATH __daemon_child")}"
        return runRootCommand(command)
    }

    private fun runRootCommand(command: String): Boolean {
        return runCatching {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
            process.outputStream.close()
            val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false
            }
            process.exitValue() == 0
        }.getOrDefault(false)
    }

    private fun shellQuote(value: String): String {
        if (value.all { it.isLetterOrDigit() || it in "_./:@=-" }) return value
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }
}

data class DaemonStatus(
    val processName: String,
    val pid: Int,
    val lastCheckAt: Long,
    val lastAction: String,
    val serviceEnabled: Boolean,
    val connected: Boolean,
    val heartbeatAgeSeconds: Long,
    val recoverCount: Int,
    val lastRecoverAt: Long,
    val attemptId: String = "",
    val attemptOwner: String = "",
    val attemptStartedAt: Long = 0L,
    val attemptFinishedAt: Long = 0L,
    val beforeServicePid: Int = 0,
    val afterServicePid: Int = 0,
    val beforeBound: Boolean = false,
    val afterBound: Boolean = false,
    val beforeBinding: Boolean = false,
    val afterBinding: Boolean = false,
    val beforeCrashed: Boolean = false,
    val afterCrashed: Boolean = false,
    val beforeConnectedAt: Long = 0L,
    val afterConnectedAt: Long = 0L,
    val beforeHeartbeatAt: Long = 0L,
    val afterHeartbeatAt: Long = 0L,
    val settingsLockOwner: String = "",
    val settingsLockLeaseUntil: Long = 0L,
    val boot: Int = -1,
    val elapsed: Long = -1,
    val scriptRevision: Int = 0,
    val reason: String = "",
    val schemaVersion: Int = 0
)

data class DaemonOperationResult(
    val success: Boolean,
    val message: String
)

internal fun DaemonStatus.isCurrent(currentBoot: Int, nowMs: Long): Boolean =
    schemaVersion == AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION &&
        scriptRevision == AutoSkipDaemonManager.SCRIPT_REVISION && boot >= 0 && boot == currentBoot &&
        elapsed >= 0 && elapsed <= nowMs / 1000 && nowMs / 1000 - elapsed <= AutoSkipDaemonManager.STATUS_STALE_AFTER_MS / 1000

internal fun shouldPromptDaemonRepair(
    daemonEnabled: Boolean,
    statusLastCheckAt: Long?,
    lastRepairAttemptAt: Long,
    now: Long,
    statusSchemaVersion: Int? = null,
    statusStaleAfterMs: Long = AutoSkipDaemonManager.STATUS_STALE_AFTER_MS,
    repairCooldownMs: Long = AutoSkipDaemonManager.AUTO_REPAIR_COOLDOWN_MS,
    requiredStatusSchemaVersion: Int = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION
): Boolean {
    if (!daemonEnabled) return false
    val statusFresh = statusLastCheckAt != null &&
        statusLastCheckAt > 0L &&
        now >= statusLastCheckAt &&
        now - statusLastCheckAt <= statusStaleAfterMs
    val statusSchemaCurrent = statusSchemaVersion != null &&
        statusSchemaVersion >= requiredStatusSchemaVersion
    if (statusFresh && statusSchemaCurrent) return false
    return lastRepairAttemptAt <= 0L || now < lastRepairAttemptAt || now - lastRepairAttemptAt >= repairCooldownMs
}