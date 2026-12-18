package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
import com.hujiayucc.hook.utils.LanguageUtils
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val DAEMON_HEARTBEAT_INTERVAL_MS = 10_000L
private const val SERVICE_HEARTBEAT_INTERVAL_MS = 60_000L
private const val NOTIFICATION_REFRESH_INTERVAL_MS = 60_000L
private const val NOTIFICATION_STALE_TIMEOUT_MS = 130_000L
private const val HEALTHY_ERROR_CLEAR_DELAY_MS = 60_000L

class AutoSkipAccessibilityService : AccessibilityService() {
    @Volatile
    private var engine: AutoSkipEngine? = null
    private val heartbeatExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "AutoSkipKeepAlive").apply { isDaemon = true }
    }
    private var notificationPackageName: String? = null
    private var notificationHidden = false
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var scheduledHeartbeatIntervalMs = 0L
    private var engineGeneration = 0
    private var consecutiveEventFailures = 0
    @Volatile
    private var lastHealthWriteAt = 0L
    @Volatile
    private var lastNotificationRefreshAt = 0L
    @Volatile
    private var foregroundStarted = false
    @Volatile
    private var healthySinceAt = 0L
    @Volatile
    private var healthErrorCleared = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        bound = this
        current = null
        if (!DeviceAccess.allowed) {
            suspendInterception()
            return
        }
        runCatching {
            ensureServiceInfo()
            recreateEngine()
            val now = System.currentTimeMillis()
            healthySinceAt = now
            lastHealthWriteAt = now
            AutoSkipHealth.markConnected(this, engineGeneration)
            AutoSkipDaemonManager.writeConfig(this, preserveExistingEnabled = true)
            refreshKeepAlive()
            current = this
        }.onFailure { error ->
            stopHeartbeat()
            runCatching { engine?.shutdown() }
            engine = null
            AutoSkipHealth.markConnectionFailure(this, "connect", error, engineGeneration)
            stopForegroundNotification()
            cancelRunningNotification(this)
        }
    }

    @Synchronized
    private fun suspendInterception() {
        stopHeartbeat()
        releaseEngine()
        stopForegroundNotification()
        cancelRunningNotification(this)
        if (current === this) {
            current = null
            AutoSkipHealth.markDisconnected(this, "authorization")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !DeviceAccess.allowed) return
        if (!ensureEngine("event")) return
        val activeEngine = engine ?: return
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val activePackage = activeRoot?.packageName?.toString().orEmpty()
        runCatching { updateRunningNotification(event, activePackage) }
            .onFailure { recordKeepAliveError("notification", it) }
        runCatching {
            activeEngine.onAccessibilityEvent(event, activePackage, activeRoot?.windowId ?: -1)
        }.onSuccess {
            consecutiveEventFailures = 0
            markHealthy()
        }.onFailure { error ->
            handleServiceError("event", error)
        }
    }

    override fun onInterrupt() {
        if (!DeviceAccess.allowed || current !== this || engine == null) return
        val now = System.currentTimeMillis()
        if (now - lastHealthWriteAt < SERVICE_HEARTBEAT_INTERVAL_MS) return
        lastHealthWriteAt = now
        AutoSkipHealth.markHeartbeat(this, engineGeneration)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            engine?.trimMemory()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (bound === this) bound = null
        AutoSkipHealth.markDisconnected(this, "unbind")
        stopHeartbeat()
        stopForegroundNotification()
        cancelRunningNotification(this)
        if (current === this) current = null
        releaseEngine()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (bound === this) bound = null
        stopHeartbeat()
        AutoSkipHealth.markDisconnected(this, "destroy")
        if (current === this) current = null
        stopForegroundNotification()
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }
        releaseEngine()
        heartbeatExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun releaseEngine() {
        val activeEngine = engine
        engine = null
        runCatching { activeEngine?.shutdown() }
    }

    @Synchronized
    private fun ensureEngine(reason: String): Boolean {
        if (!DeviceAccess.allowed || bound !== this) return false
        if (engine != null) return true
        return runCatching {
            recreateEngine()
            val now = System.currentTimeMillis()
            healthySinceAt = now
            lastHealthWriteAt = now
            AutoSkipHealth.markConnected(this, engineGeneration)
            current = this
            true
        }.onFailure { error ->
            current = null
            AutoSkipHealth.markConnectionFailure(this, "engine_$reason", error, engineGeneration)
            stopForegroundNotification()
            cancelRunningNotification(this)
        }.getOrDefault(false)
    }

    @Synchronized
    private fun refreshKeepAlive() {
        if (bound !== this) return
        if (!DeviceAccess.allowed) return suspendInterception()
        val serviceKeepAliveEnabled = AutoSkipSettings.serviceKeepAliveEnabled(this)
        val daemonKeepAliveEnabled = AutoSkipSettings.daemonKeepAliveEnabled(this)
        val engineReady = serviceKeepAliveEnabled && ensureEngine("keep_alive")
        if (shouldRunAccessibilityForeground(serviceKeepAliveEnabled, engineReady)) {
            updateRunningNotification()
        } else {
            stopForegroundNotification()
            cancelRunningNotification(this)
        }
        if (keepAliveHeartbeatRequired(serviceKeepAliveEnabled, daemonKeepAliveEnabled)) {
            startHeartbeat(heartbeatIntervalMs(serviceKeepAliveEnabled, daemonKeepAliveEnabled))
        } else {
            stopHeartbeat()
        }
    }

    @Synchronized
    private fun startHeartbeat(intervalMs: Long) {
        val activeFuture = heartbeatFuture
        if (activeFuture != null && !activeFuture.isCancelled && !activeFuture.isDone &&
            scheduledHeartbeatIntervalMs == intervalMs
        ) {
            return
        }
        activeFuture?.cancel(false)
        scheduledHeartbeatIntervalMs = intervalMs
        heartbeatFuture = heartbeatExecutor.scheduleWithFixedDelay(
            {
                runCatching { keepAliveTick() }
                    .onFailure { error -> recordKeepAliveError("heartbeat", error) }
            },
            intervalMs,
            intervalMs,
            TimeUnit.MILLISECONDS
        )
    }

    @Synchronized
    private fun stopHeartbeat() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        scheduledHeartbeatIntervalMs = 0L
    }

    @Synchronized
    private fun keepAliveTick() {
        if (!DeviceAccess.allowed || bound !== this) return stopHeartbeat()
        val serviceKeepAliveEnabled = AutoSkipSettings.serviceKeepAliveEnabled(this)
        val daemonKeepAliveEnabled = AutoSkipSettings.daemonKeepAliveEnabled(this)
        if (!serviceKeepAliveEnabled) {
            stopForegroundNotification()
            cancelRunningNotification(this)
        }
        if (!keepAliveHeartbeatRequired(serviceKeepAliveEnabled, daemonKeepAliveEnabled)) {
            stopHeartbeat()
            return
        }
        val engineReady = ensureEngine("heartbeat")
        val now = System.currentTimeMillis()
        val writeIntervalMs = healthWriteIntervalMs(serviceKeepAliveEnabled, daemonKeepAliveEnabled)
        if (engineReady && now - lastHealthWriteAt >= writeIntervalMs) {
            lastHealthWriteAt = now
            AutoSkipHealth.markHeartbeat(this, engineGeneration)
        }
        if (shouldRunAccessibilityForeground(serviceKeepAliveEnabled, engineReady) &&
            now - lastNotificationRefreshAt >= NOTIFICATION_REFRESH_INTERVAL_MS
        ) {
            updateRunningNotification()
        }
        if (!engineReady) {
            stopForegroundNotification()
            cancelRunningNotification(this)
        }
        startHeartbeat(heartbeatIntervalMs(serviceKeepAliveEnabled, daemonKeepAliveEnabled))
        if (engineReady) markHealthy(now)
    }

    private fun ensureServiceInfo() {
        val info = serviceInfo ?: return
        val requiredEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or
            AccessibilityEvent.TYPE_VIEW_FOCUSED
        info.eventTypes = info.eventTypes or requiredEvents
        // A positive timeout lets a late starting-window event replace the actual activity.
        // Throttle evaluations in AutoSkipEngine after every window transition has been observed.
        info.notificationTimeout = 0L
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        serviceInfo = info
    }

    @Synchronized
    private fun recreateEngine() {
        check(DeviceAccess.allowed && bound === this)
        val previousEngine = engine
        engine = null
        runCatching { previousEngine?.shutdown() }
        engineGeneration += 1
        consecutiveEventFailures = 0
        engine = AutoSkipEngine(this) { stage, error ->
            handleEngineError(stage, error)
        }
    }

    private fun handleServiceError(stage: String, error: Throwable) {
        recordKeepAliveError(stage, error)
        consecutiveEventFailures += 1
        if (consecutiveEventFailures >= MAX_CONSECUTIVE_FAILURES) {
            runCatching {
                recreateEngine()
                val now = System.currentTimeMillis()
                healthySinceAt = now
                lastHealthWriteAt = now
                AutoSkipHealth.markConnected(this, engineGeneration)
                current = this
            }.onFailure { restartError ->
                current = null
                AutoSkipHealth.markConnectionFailure(this, "engine_recreate", restartError, engineGeneration)
                stopForegroundNotification()
                cancelRunningNotification(this)
            }
        }
    }

    private fun recordKeepAliveError(stage: String, error: Throwable) {
        healthySinceAt = 0L
        healthErrorCleared = false
        AutoSkipHealth.recordError(this, stage, error, engineGeneration)
    }

    private fun handleEngineError(stage: String, error: Throwable) {
        handleServiceError("engine_$stage", error)
    }

    private fun markHealthy(now: Long = System.currentTimeMillis()) {
        if (healthySinceAt == 0L) healthySinceAt = now
        if (!healthErrorCleared && shouldClearHealthError(healthySinceAt, now, HEALTHY_ERROR_CLEAR_DELAY_MS)) {
            healthErrorCleared = true
            AutoSkipHealth.clearError(this, engineGeneration)
        }
    }

    private fun markNotificationEventIfNeeded(event: AccessibilityEvent, packageName: String) {
        val now = System.currentTimeMillis()
        if (now - lastHealthWriteAt < DAEMON_HEARTBEAT_INTERVAL_MS) return
        val serviceKeepAliveEnabled = AutoSkipSettings.serviceKeepAliveEnabled(this)
        val daemonKeepAliveEnabled = AutoSkipSettings.daemonKeepAliveEnabled(this)
        val writeIntervalMs = healthWriteIntervalMs(serviceKeepAliveEnabled, daemonKeepAliveEnabled)
            .takeIf { it > 0L }
            ?: SERVICE_HEARTBEAT_INTERVAL_MS
        if (now - lastHealthWriteAt < writeIntervalMs) return
        lastHealthWriteAt = now
        AutoSkipHealth.markNotificationEvent(
            this,
            engineGeneration,
            event.eventType,
            event.packageName?.toString().orEmpty(),
            packageName
        )
    }

    // Serialize event, heartbeat and settings updates. A title filter alone would leave
    // the previous app's notification visible, including when returning to that same app.
    @Synchronized
    private fun updateRunningNotification(event: AccessibilityEvent? = null, activePackage: String? = null) {
        if (bound !== this || engine == null || !DeviceAccess.allowed) return
        val active = activePackage ?: runCatching { rootInActiveWindow?.packageName?.toString() }
            .getOrNull().orEmpty()
        val source = event?.packageName?.toString().orEmpty()
        val wasHidden = notificationHidden
        notificationHidden = shouldHideAutoSkipNotification(active, event?.eventType ?: 0, source, wasHidden)
        if (notificationHidden) {
            if (!wasHidden || event == null) {
                stopForegroundNotification()
                cancelRunningNotification(this)
                lastNotificationRefreshAt = System.currentTimeMillis()
            }
            if (event != null) markNotificationEventIfNeeded(event, "")
            return
        }

        val activeTitle = active.takeUnless(::isIgnoredNotificationPackage).orEmpty()
        val title = if (event == null) activeTitle else selectNotificationTitlePackageName(
            eventType = event.eventType,
            eventPackageName = source.takeUnless(::isIgnoredNotificationPackage).orEmpty(),
            activeWindowPackageName = activeTitle
        )
        if (event != null) markNotificationEventIfNeeded(event, title)
        val titleChanged = title.isNotBlank() && title != notificationPackageName
        if (titleChanged) notificationPackageName = title
        if (event != null && !wasHidden && !titleChanged) return
        if (event != null && !AutoSkipSettings.serviceKeepAliveEnabled(this)) return
        lastNotificationRefreshAt = System.currentTimeMillis()
        val notification = buildRunningNotification(this, notificationPackageName, engineGeneration)
        val foregroundUpdated = runCatching {
            startForeground(NOTIFICATION_ID, notification)
            foregroundStarted = true
            true
        }.onFailure { error ->
            AutoSkipHealth.recordError(this, "foreground", error, engineGeneration)
        }.getOrDefault(false)
        if (!foregroundUpdated) {
            postNotification(this, notification, engineGeneration)
        }
    }

    private fun stopForegroundNotification() {
        if (!foregroundStarted) return
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onSuccess { foregroundStarted = false }
            .onFailure { recordKeepAliveError("stop_foreground", it) }
    }

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "auto_skip_service"
        private const val NOTIFICATION_ID = 2601
        private const val MAX_CONSECUTIVE_FAILURES = 3
        @Volatile
        private var current: AutoSkipAccessibilityService? = null
        @Volatile
        private var bound: AutoSkipAccessibilityService? = null

        internal fun onAccessChanged(context: Context) {
            SkipPolicy.changed()
            val service = bound
            if (!DeviceAccess.allowed) {
                SkipPolicy.latestPreview = ""
                service?.suspendInterception() ?: cancelRunningNotification(context)
            } else if (service != null) {
                runCatching {
                    service.ensureServiceInfo()
                    service.ensureEngine("authorized")
                    service.refreshKeepAlive()
                }.onFailure { service.recordKeepAliveError("authorization", it) }
            }
            runCatching {
                android.service.quicksettings.TileService.requestListeningState(
                    context, android.content.ComponentName(context, SkipTile::class.java)
                )
            }.onFailure { android.util.Log.w("AutoSkip", "Could not refresh the Quick Settings tile") }
        }

        fun isConnectedInCurrentProcess(): Boolean {
            return current != null
        }

        fun isRuntimeConnected(context: Context): Boolean {
            return isConnectedInCurrentProcess() || AutoSkipHealth.hasFreshHeartbeat(context)
        }

        private fun buildRunningNotification(
            context: Context,
            packageName: String?,
            generation: Int = 0
        ): Notification {
            val appContext = context.applicationContext
            createNotificationChannel(appContext)
            val intent = Intent(appContext, AutoSkipRulesActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_auto_skip_notification)
                .setContentTitle(notificationTitle(appContext, packageName))
                .setContentText(appContext.getString(R.string.auto_skip_accessibility_status_on))
                .setContentIntent(pendingIntent)
                .addAction(0, if (SkipPolicy.paused(appContext)) appContext.getString(R.string.dashboard_resume)
                    else appContext.getString(R.string.skip_extra_pause_fifteen_action), SkipPauseReceiver.action(appContext))
                .addAction(0, appContext.getString(R.string.auto_skip_hit_logs),
                    PendingIntent.getActivity(appContext, 309, FeatureHub.intent(appContext, "logs"),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(NOTIFICATION_STALE_TIMEOUT_MS)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        }

        private fun postNotification(context: Context, notification: Notification, generation: Int) {
            val appContext = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            runCatching {
                NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
            }.onFailure { error ->
                AutoSkipHealth.recordError(appContext, "notification", error, generation)
            }
        }

        private fun notificationTitle(context: Context, packageName: String?): String {
            val cleanPackageName = packageName?.takeIf { !isIgnoredNotificationPackage(it) }
                ?: AutoSkipHealth.read(context)?.let { state ->
                    state.lastTitlePackageName.takeIf { !isIgnoredNotificationPackage(it) }
                        ?: state.lastEventPackageName.takeIf { !isIgnoredNotificationPackage(it) }
                }
            if (cleanPackageName.isNullOrBlank()) return context.getString(R.string.auto_skip_notification_title)
            return runCatching {
                val appInfo = context.packageManager.getApplicationInfo(cleanPackageName, 0)
                LanguageUtils.localizedAppLabel(context, appInfo)
            }.getOrDefault(cleanPackageName)
        }

        private fun isIgnoredNotificationPackage(packageName: String?): Boolean {
            if (packageName.isNullOrBlank()) return true
            val normalized = packageName.lowercase(Locale.ROOT)
            return hidesAutoSkipNotification(normalized) ||
                normalized == "android" ||
                normalized == "system" ||
                normalized == "com.android.systemui" ||
                normalized == "com.miui.securitycenter" ||
                normalized.endsWith(".systemui") ||
                normalized.endsWith(".permissioncontroller")
        }

        private fun createNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    context.getString(R.string.auto_skip_notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        private fun cancelRunningNotification(context: Context) {
            runCatching { NotificationManagerCompat.from(context.applicationContext).cancel(NOTIFICATION_ID) }
        }

        internal fun refreshConnectedNotification() {
            val service = current ?: return
            service.mainExecutor.execute {
                if (current !== service) return@execute
                runCatching { service.refreshKeepAlive() }
                    .onFailure { service.recordKeepAliveError("refresh_notification", it) }
            }
        }

        fun refreshRunningNotification(context: Context) {
            AutoSkipDaemonManager.writeConfig(context, preserveExistingEnabled = true)
            if (!DeviceAccess.allowed) {
                bound?.suspendInterception() ?: cancelRunningNotification(context)
                return
            }
            val service = current
            if (service != null) {
                service.refreshKeepAlive()
                return
            }
            if (AutoSkipHealth.hasFreshHeartbeat(context)) {
                // Only the accessibility process can check the live foreground window.
                FeatureHub.requestNotificationRefresh(context)
            } else {
                cancelRunningNotification(context)
            }
        }
    }
}

private fun hidesAutoSkipNotification(packageName: String): Boolean =
    packageName == "miui.systemui.plugin" || packageName == "com.xiaomi.subscreencenter"

internal fun shouldHideAutoSkipNotification(
    activePackage: String,
    eventType: Int,
    eventPackage: String,
    previouslyHidden: Boolean
): Boolean {
    // A rear display may send events while a completely different app is in front.
    if (activePackage.isNotBlank()) return hidesAutoSkipNotification(activePackage)
    if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && eventPackage.isNotBlank()) {
        return hidesAutoSkipNotification(eventPackage)
    }
    return previouslyHidden
}

internal fun shouldRunAccessibilityForeground(
    serviceKeepAliveEnabled: Boolean,
    engineReady: Boolean
): Boolean {
    return serviceKeepAliveEnabled && engineReady
}

internal fun keepAliveHeartbeatRequired(
    serviceKeepAliveEnabled: Boolean,
    daemonKeepAliveEnabled: Boolean
): Boolean {
    return serviceKeepAliveEnabled || daemonKeepAliveEnabled
}

internal fun heartbeatIntervalMs(
    serviceKeepAliveEnabled: Boolean,
    daemonKeepAliveEnabled: Boolean
): Long {
    return if (daemonKeepAliveEnabled) {
        DAEMON_HEARTBEAT_INTERVAL_MS
    } else if (serviceKeepAliveEnabled) {
        SERVICE_HEARTBEAT_INTERVAL_MS
    } else {
        0L
    }
}

internal fun healthWriteIntervalMs(
    serviceKeepAliveEnabled: Boolean,
    daemonKeepAliveEnabled: Boolean
): Long {
    return if (daemonKeepAliveEnabled) {
        DAEMON_HEARTBEAT_INTERVAL_MS
    } else if (serviceKeepAliveEnabled) {
        SERVICE_HEARTBEAT_INTERVAL_MS
    } else {
        0L
    }
}

internal fun shouldClearHealthError(
    healthySinceAt: Long,
    now: Long,
    clearDelayMs: Long
): Boolean {
    return healthySinceAt > 0L && now >= healthySinceAt && now - healthySinceAt >= clearDelayMs
}

internal fun isServiceHeartbeatFresh(
    serviceConnected: Boolean,
    lastHeartbeatAt: Long,
    now: Long,
    freshWindowMs: Long
): Boolean {
    if (!serviceConnected || lastHeartbeatAt <= 0L) return false
    val ageMs = now - lastHeartbeatAt
    return ageMs in 0..freshWindowMs
}

internal fun selectNotificationTitlePackageName(
    eventType: Int,
    eventPackageName: String,
    activeWindowPackageName: String
): String {
    return when (eventType) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> eventPackageName.ifBlank { activeWindowPackageName }
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED,
        AccessibilityEvent.TYPE_VIEW_FOCUSED -> activeWindowPackageName.ifBlank { eventPackageName }
        else -> ""
    }
}
