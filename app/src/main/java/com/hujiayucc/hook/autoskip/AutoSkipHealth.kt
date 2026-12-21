package com.hujiayucc.hook.autoskip

import android.content.Context
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONObject

object AutoSkipHealth {
    const val HEARTBEAT_FRESH_WINDOW_MS = 120_000L

    private const val HEALTH_FILE = "autoskip_health.json"
    private const val MAX_ERROR_LENGTH = 160

    private val lock = Any()
    private var writer: ExecutorService? = null
    private var cachedState = AutoSkipHealthState()
    private var pendingState: AutoSkipHealthState? = null
    private var writeScheduled = false
    private var lastWrittenJson = ""

    private fun writerLocked(): ExecutorService {
        return writer ?: Executors.newSingleThreadExecutor { task ->
            Thread(task, "AutoSkipHealthWriter").apply { isDaemon = true }
        }.also { writer = it }
    }

    fun stateFile(context: Context): File {
        return File(context.applicationContext.noBackupFilesDir, HEALTH_FILE)
    }

    const val DAEMON_FRESH_WINDOW_MS = 45_000L
    fun freshWindow(context: Context): Long {
        return if (AutoSkipDaemonManager.verifiedRunning(context))
            DAEMON_FRESH_WINDOW_MS else HEARTBEAT_FRESH_WINDOW_MS
    }

    fun hasFreshHeartbeat(
        context: Context,
        now: Long = System.currentTimeMillis(),
        freshWindowMs: Long = freshWindow(context)
    ): Boolean {
        return hasFreshHeartbeat(read(context), now, freshWindowMs)
    }

    fun hasFreshHeartbeat(
        state: AutoSkipHealthState?,
        now: Long,
        freshWindowMs: Long = HEARTBEAT_FRESH_WINDOW_MS
    ): Boolean {
        if (state?.serviceConnected != true || state.lastHeartbeatAt <= 0L) return false
        val ageMs = if (state.heartbeatElapsed >= 0L)
            android.os.SystemClock.elapsedRealtime() - state.heartbeatElapsed else now - state.lastHeartbeatAt
        return ageMs in 0..freshWindowMs
    }

    fun markConnected(context: Context, engineGeneration: Int) {
        val now = System.currentTimeMillis()
        update(context) { state ->
            state.copy(
                serviceConnected = true,
                lastConnectedAt = now,
                lastHeartbeatAt = now,
                heartbeatElapsed = android.os.SystemClock.elapsedRealtime(),
                engineGeneration = engineGeneration,
                lastDisconnectReason = ""
            )
        }
    }

    fun markHeartbeat(context: Context, engineGeneration: Int) {
        val now = System.currentTimeMillis()
        update(context) { state ->
            state.copy(
                serviceConnected = true,
                lastHeartbeatAt = now,
                heartbeatElapsed = android.os.SystemClock.elapsedRealtime(),
                engineGeneration = engineGeneration
            )
        }
    }

    fun markEvent(context: Context, engineGeneration: Int, packageName: String = "") {
        val now = System.currentTimeMillis()
        update(context) { state ->
            state.copy(
                serviceConnected = true,
                lastHeartbeatAt = now,
                heartbeatElapsed = android.os.SystemClock.elapsedRealtime(),
                lastEventAt = now,
                lastEventPackageName = packageName.ifBlank { state.lastEventPackageName },
                engineGeneration = engineGeneration
            )
        }
    }

    fun markNotificationEvent(
        context: Context,
        engineGeneration: Int,
        eventType: Int,
        eventPackageName: String,
        titlePackageName: String
    ) {
        val now = System.currentTimeMillis()
        update(context) { state ->
            state.copy(
                serviceConnected = true,
                lastHeartbeatAt = now,
                heartbeatElapsed = android.os.SystemClock.elapsedRealtime(),
                lastEventAt = now,
                lastRawEventType = eventType,
                lastRawEventPackageName = eventPackageName,
                lastTitlePackageName = titlePackageName.ifBlank { state.lastTitlePackageName },
                lastEventPackageName = titlePackageName.ifBlank { state.lastEventPackageName },
                engineGeneration = engineGeneration
            )
        }
    }

    fun markCurrentPackage(context: Context, engineGeneration: Int, packageName: String) {
        if (packageName.isBlank() || packageName == cachedState.lastEventPackageName) return
        val now = System.currentTimeMillis()
        update(context) { state ->
            state.copy(
                serviceConnected = true,
                lastHeartbeatAt = now,
                heartbeatElapsed = android.os.SystemClock.elapsedRealtime(),
                lastEventPackageName = packageName,
                lastTitlePackageName = packageName,
                engineGeneration = engineGeneration
            )
        }
    }

    fun markDisconnected(context: Context, reason: String) {
        update(context) { state ->
            state.copy(
                serviceConnected = false,
                lastDisconnectReason = reason.take(MAX_ERROR_LENGTH)
            )
        }
    }

    fun markConnectionFailure(
        context: Context,
        stage: String,
        error: Throwable,
        engineGeneration: Int
    ) {
        update(context) { state ->
            state.copy(
                serviceConnected = false,
                engineGeneration = engineGeneration,
                lastError = errorMessage(stage, error),
                lastDisconnectReason = "connect_failed"
            )
        }
    }

    fun recordError(context: Context, stage: String, error: Throwable, engineGeneration: Int) {
        update(context) { state ->
            state.copy(
                engineGeneration = engineGeneration,
                lastError = errorMessage(stage, error)
            )
        }
    }

    private fun errorMessage(stage: String, error: Throwable): String {
        return buildString {
            append(stage)
            append(": ")
            append(error.javaClass.simpleName)
            error.message?.takeIf { it.isNotBlank() }?.let { detail ->
                append(": ")
                append(detail)
            }
        }.take(MAX_ERROR_LENGTH)
    }

    fun clearError(context: Context, engineGeneration: Int) {
        update(context) { state ->
            if (state.lastError.isBlank()) {
                state
            } else {
                state.copy(
                    engineGeneration = engineGeneration,
                    lastError = ""
                )
            }
        }
    }

    fun read(context: Context): AutoSkipHealthState? {
        return runCatching {
            val file = stateFile(context)
            if (!AutoSkipAtomicFile.exists(file)) return null
            val data = JSONObject(AutoSkipAtomicFile.readText(file))
            val boot = AutoSkipDaemonManager.boot(context)
            if (boot >= 0 && data.optInt("boot", -1) != boot) return null
            AutoSkipHealthState.fromJson(data)
        }.getOrNull()
    }

    private fun update(context: Context, transform: (AutoSkipHealthState) -> AutoSkipHealthState) {
        synchronized(lock) {
            val nextState = transform(cachedState)
            if (nextState == cachedState) return
            cachedState = nextState
            pendingState = nextState
            if (!writeScheduled) {
                writeScheduled = true
                val app = context.applicationContext
                writerLocked().execute { drainPendingWrites(app) }
            }
        }
    }

    private fun drainPendingWrites(context: Context) {
        while (true) {
            val state: AutoSkipHealthState
            synchronized(lock) {
                state = pendingState ?: run {
                    writeScheduled = false
                    return
                }
                pendingState = null
            }
            val json = state.toJson().put("boot", AutoSkipDaemonManager.boot(context)).toString()
            if (json != lastWrittenJson && writeState(context, json)) {
                lastWrittenJson = json
            }
        }
    }

    private fun writeState(context: Context, json: String): Boolean {
        return runCatching {
            AutoSkipAtomicFile.writeText(stateFile(context), json)
            true
        }.getOrDefault(false)
    }
}

data class AutoSkipHealthState(
    val serviceConnected: Boolean = false,
    val lastConnectedAt: Long = 0L,
    val lastHeartbeatAt: Long = 0L,
    val heartbeatElapsed: Long = -1L,
    val lastEventAt: Long = 0L,
    val lastEventPackageName: String = "",
    val lastRawEventType: Int = 0,
    val lastRawEventPackageName: String = "",
    val lastTitlePackageName: String = "",
    val engineGeneration: Int = 0,
    val lastError: String = "",
    val lastDisconnectReason: String = ""
) {
    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("serviceConnected", serviceConnected)
            put("lastConnectedAt", lastConnectedAt)
            put("lastHeartbeatAt", lastHeartbeatAt)
            put("heartbeatElapsed", heartbeatElapsed)
            put("lastEventAt", lastEventAt)
            put("lastEventPackageName", lastEventPackageName)
            put("lastRawEventType", lastRawEventType)
            put("lastRawEventPackageName", lastRawEventPackageName)
            put("lastTitlePackageName", lastTitlePackageName)
            put("engineGeneration", engineGeneration)
            put("lastError", lastError)
            put("lastDisconnectReason", lastDisconnectReason)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): AutoSkipHealthState {
            return AutoSkipHealthState(
                serviceConnected = obj.optBoolean("serviceConnected", false),
                lastConnectedAt = obj.optLong("lastConnectedAt", 0L),
                lastHeartbeatAt = obj.optLong("lastHeartbeatAt", 0L),
                heartbeatElapsed = obj.optLong("heartbeatElapsed", -1L),
                lastEventAt = obj.optLong("lastEventAt", 0L),
                lastEventPackageName = obj.optString("lastEventPackageName"),
                lastRawEventType = obj.optInt("lastRawEventType", 0),
                lastRawEventPackageName = obj.optString("lastRawEventPackageName"),
                lastTitlePackageName = obj.optString("lastTitlePackageName"),
                engineGeneration = obj.optInt("engineGeneration", 0),
                lastError = obj.optString("lastError"),
                lastDisconnectReason = obj.optString("lastDisconnectReason")
            )
        }
    }
}
