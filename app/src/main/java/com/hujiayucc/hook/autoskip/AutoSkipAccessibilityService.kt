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
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

private const val DAEMON_HEARTBEAT_INTERVAL_MS = 10_000L
private const val SERVICE_HEARTBEAT_INTERVAL_MS = 60_000L
private const val NOTIFICATION_REFRESH_INTERVAL_MS = 60_000L
private const val NOTIFICATION_STALE_TIMEOUT_MS = 130_000L
private const val HEALTHY_ERROR_CLEAR_DELAY_MS = 60_000L

class AutoSkipAccessibilityService : AccessibilityService() {
    @Volatile
    private var engine: AutoSkipEngine? = null
    private val main = Handler(Looper.getMainLooper())
    private val timer = Runnable { keepAliveTick() }
    private val retry = Runnable {
        recovering = false
        refreshKeepAlive()
    }
    private var retries = 0
    @Volatile private var recovering = false
    @Volatile private var fallback = false
    @Volatile private var notificationHidden = false
    @Volatile private var foregroundStarted = false
    private var notificationPackageName: String? = null
    private var engineGeneration = 0
    private var consecutiveEventFailures = 0
    private var workerFailures = 0
    private var lastHealthWriteAt = 0L
    private var lastNotificationRefreshAt = 0L
    private var healthySinceAt = 0L
    private var healthErrorCleared = false
    private var listening = false
    private var serviceActive = false
    private var daemonActive = false
    private var probePending = false
    private var lastProbe = -1L
    private var lastMode = ""
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (bound === this@AutoSkipAccessibilityService) refreshKeepAlive()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        bound?.takeIf { it !== this }?.detach("replaced")
        bound = this
        if (!listening) listening = runCatching {
            ContextCompat.registerReceiver(this, changes, IntentFilter().apply {
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction("android.os.action.POWER_SAVE_WHITELIST_CHANGED")
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_TIME_CHANGED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.getOrDefault(false)
        resetRetries()
        refreshKeepAlive()
    }

    private fun resetRetries() {
        main.removeCallbacks(retry)
        recovering = false
        retries = 0
    }

    private fun transition(mode: String) {
        if (lastMode == mode) return
        lastMode = mode
        DaemonDiagnostics.record(this, mode)
    }

    private fun suspendInterception(reason: String) {
        main.removeCallbacks(timer)
        resetRetries()
        if (reason != "pause_timed") serviceActive = false
        daemonActive = false
        lastProbe = -1
        releaseEngine()
        if (current === this) current = null
        if (lastMode != reason) AutoSkipHealth.markDisconnected(this, reason)
        transition(reason)
        if (reason != "pause_timed") dismiss()
    }

    private fun dismiss() {
        stopForegroundNotification()
        fallback = false
        cancelRunningNotification(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || bound !== this || !DeviceAccess.allowed || !AutoSkipSettings.isEnabled(this)) return
        if (SkipPolicy.paused(this)) {
            if (foregroundStarted || fallback || notificationHidden) runCatching { updateRunningNotification(event) }
            return
        }
        if (current !== this) return
        val activeEngine = engine ?: return
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val activePackage = activeRoot?.packageName?.toString().orEmpty()
        runCatching { if (foregroundStarted || fallback || notificationHidden) updateRunningNotification(event, activePackage) }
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
        // An interruption only stops feedback. It cannot prove engine health.
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            engine?.trimMemory()
        }
    }

    private fun detach(reason: String) {
        if (listening) runCatching { unregisterReceiver(changes) }
        listening = false
        if (bound !== this) return
        suspendInterception(reason)
        bound = null
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach("unbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach("destroy")
        super.onDestroy()
    }

    private fun releaseEngine() {
        val previous = engine
        engine = null
        runCatching { previous?.shutdown() }
    }

    private fun engineFailure(stage: String, error: Throwable) {
        releaseEngine()
        current = null
        main.removeCallbacks(timer)
        dismiss()
        AutoSkipHealth.markConnectionFailure(this, stage, error, engineGeneration)
        val delay = RETRY_DELAYS.getOrNull(retries++)
        recovering = delay != null
        transition(if (recovering) "engine_retry" else "engine_failed")
        if (delay != null) main.postDelayed(retry, delay)
    }

    private fun ensureEngine(): Boolean {
        if (engine != null) return true
        if (recovering || retries > RETRY_DELAYS.size) return false
        val generation = ++engineGeneration
        return try {
            ensureServiceInfo()
            consecutiveEventFailures = 0
            workerFailures = 0
            engine = AutoSkipEngine(this) { stage, error ->
                main.post {
                    if (current === this && generation == engineGeneration) handleServiceError("engine_$stage", error)
                }
            }
            current = this
            healthySinceAt = SystemClock.elapsedRealtime()
            lastHealthWriteAt = healthySinceAt
            healthErrorCleared = false
            AutoSkipHealth.markConnected(this, generation)
            true
        } catch (failure: Exception) {
            engineFailure("engine_connect", failure)
            false
        }
    }

    // Only a completed pass on the service looper can advance the heartbeat.
    private fun keepAliveTick() = refreshKeepAlive(forceNotification = false)

    private fun refreshKeepAlive(forceNotification: Boolean = true) {
        if (bound !== this) return
        main.removeCallbacks(timer)
        if (!DeviceAccess.allowed) return suspendInterception("authorization")
        if (!AutoSkipSettings.isEnabled(this)) return suspendInterception("inactive")
        val pause = featurePrefs().getLong("pause", 0L)
        if (pause == Long.MAX_VALUE) return suspendInterception("pause_manual")
        val remaining = pause - System.currentTimeMillis()
        val service = AutoSkipSettings.serviceKeepAliveEnabled(this)
        val serviceChanged = serviceActive != service
        serviceActive = service
        val now = SystemClock.elapsedRealtime()
        if (remaining > 0) {
            suspendInterception("pause_timed")
            if (service) refreshNotification() else dismiss()
            main.postDelayed(timer, minOf(remaining, SERVICE_HEARTBEAT_INTERVAL_MS))
            return
        }
        if (!ensureEngine()) return
        val requested = AutoSkipSettings.daemonKeepAliveEnabled(this)
        if (!requested) daemonActive = false
        if (requested && !probePending && (forceNotification || lastProbe < 0 ||
                now - lastProbe >= SERVICE_HEARTBEAT_INTERVAL_MS)) {
            probePending = true
            lastProbe = now
            AutoSkipKeepAliveCoordinator.probe(applicationContext) { active ->
                probePending = false
                if (current === this && active != daemonActive) {
                    daemonActive = active
                    refreshKeepAlive(false)
                }
            }
        }
        val interval = heartbeatIntervalMs(service, daemonActive)
        if (interval > 0 && now - lastHealthWriteAt >= interval) {
            AutoSkipHealth.markHeartbeat(this, engineGeneration)
            lastHealthWriteAt = now
        }
        if (!service) {
            if (forceNotification || serviceChanged || foregroundStarted || fallback) dismiss()
        } else if (forceNotification || serviceChanged || lastNotificationRefreshAt == 0L ||
            now - lastNotificationRefreshAt >= NOTIFICATION_REFRESH_INTERVAL_MS || lastMode == "pause_timed")
            refreshNotification()
        transition(when {
            !service && AutoSkipSettings.serviceRequested(this) -> "battery"
            fallback -> "fallback"
            foregroundStarted -> "foreground"
            else -> "engine_ready"
        })
        markHealthy(now)
        if (interval > 0) main.postDelayed(timer, (interval - (now - lastHealthWriteAt)).coerceIn(1L, interval))
        else if (requested) main.postDelayed(timer, SERVICE_HEARTBEAT_INTERVAL_MS)
    }

    private fun refreshNotification() {
        runCatching { updateRunningNotification() }.onFailure { recordKeepAliveError("notification", it) }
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

    private fun handleServiceError(stage: String, error: Throwable) {
        recordKeepAliveError(stage, error)
        val failures = if (stage.startsWith("engine_")) ++workerFailures else ++consecutiveEventFailures
        if (failures >= MAX_CONSECUTIVE_FAILURES) engineFailure(stage, error)
    }

    private fun recordKeepAliveError(stage: String, error: Throwable) {
        healthySinceAt = 0L
        healthErrorCleared = false
        AutoSkipHealth.recordError(this, stage, error, engineGeneration)
    }

    private fun markHealthy(now: Long = SystemClock.elapsedRealtime()) {
        if (healthySinceAt == 0L) healthySinceAt = now
        if (!healthErrorCleared && shouldClearHealthError(healthySinceAt, now, HEALTHY_ERROR_CLEAR_DELAY_MS)) {
            retries = 0
            workerFailures = 0
            healthErrorCleared = true
            AutoSkipHealth.clearError(this, engineGeneration)
        }
    }

    private fun markNotificationEventIfNeeded(event: AccessibilityEvent, packageName: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHealthWriteAt < DAEMON_HEARTBEAT_INTERVAL_MS) return
        val serviceKeepAliveEnabled = serviceActive
        val daemonKeepAliveEnabled = daemonActive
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
        if (bound !== this || !DeviceAccess.allowed || !serviceActive) return
        val active = activePackage ?: runCatching { rootInActiveWindow?.packageName?.toString() }
            .getOrNull().orEmpty()
        val source = event?.packageName?.toString().orEmpty()
        val wasHidden = notificationHidden
        notificationHidden = shouldHideAutoSkipNotification(active, event?.eventType ?: 0, source, wasHidden)
        if (notificationHidden) {
            if (!wasHidden || event == null) {
                dismiss()
                lastNotificationRefreshAt = SystemClock.elapsedRealtime()
            }
            if (event != null && engine != null) markNotificationEventIfNeeded(event, "")
            return
        }

        val activeTitle = active.takeUnless(::isIgnoredNotificationPackage).orEmpty()
        val title = if (event == null) activeTitle else selectNotificationTitlePackageName(
            eventType = event.eventType,
            eventPackageName = source.takeUnless(::isIgnoredNotificationPackage).orEmpty(),
            activeWindowPackageName = activeTitle
        )
        if (event != null && engine != null) markNotificationEventIfNeeded(event, title)
        val titleChanged = title.isNotBlank() && title != notificationPackageName
        if (titleChanged) notificationPackageName = title
        if (event != null && !wasHidden && !titleChanged) return
        lastNotificationRefreshAt = SystemClock.elapsedRealtime()
        val notification = buildRunningNotification(this, notificationPackageName, engineGeneration)
        val foregroundUpdated = runCatching {
            startForeground(NOTIFICATION_ID, notification)
            foregroundStarted = true
            fallback = false
            true
        }.onFailure { error ->
            recordKeepAliveError("foreground", error)
        }.getOrDefault(false)
        if (!foregroundUpdated) {
            fallback = !foregroundStarted && postNotification(this, notification, engineGeneration)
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
        private val RETRY_DELAYS = longArrayOf(2_000L, 5_000L, 15_000L)
        private const val MAX_CONSECUTIVE_FAILURES = 3
        @Volatile
        private var current: AutoSkipAccessibilityService? = null
        @Volatile
        private var bound: AutoSkipAccessibilityService? = null

        internal fun onAccessChanged(context: Context) {
            SkipPolicy.changed()
            if (bound != null) refreshConnectedNotification() else if (!DeviceAccess.allowed) cancelRunningNotification(context)
            runCatching {
                android.service.quicksettings.TileService.requestListeningState(
                    context, android.content.ComponentName(context, SkipTile::class.java)
                )
            }.onFailure { android.util.Log.w("AutoSkip", "Could not refresh the Quick Settings tile") }
        }

        fun isConnectedInCurrentProcess(): Boolean {
            return current != null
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
                .setContentText(appContext.getString(if (SkipPolicy.paused(context))
                    R.string.watch_paused else R.string.auto_skip_accessibility_status_on))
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

        private fun postNotification(context: Context, notification: Notification, generation: Int): Boolean {
            val appContext = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return false
            return runCatching {
                NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
            }.onFailure { error ->
                AutoSkipHealth.recordError(appContext, "notification", error, generation)
            }.isSuccess
        }

        private fun notificationTitle(context: Context, packageName: String?): String {
            val cleanPackageName = packageName?.takeIf { !isIgnoredNotificationPackage(it) }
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

        internal fun runtime(context: Context): KeepAliveState {
            val service = bound
            val manager = context.getSystemService(NotificationManager::class.java)
            val notifications = runCatching {
                manager.areNotificationsEnabled() &&
                    manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
            }.getOrDefault(false)
            return KeepAliveState(AutoSkipSettings.isEnabled(context), SkipPolicy.paused(context), DeviceAccess.allowed,
                service != null, service != null && current === service, service?.recovering == true,
                service?.foregroundStarted == true, service?.fallback == true, service?.notificationHidden == true,
                AutoSkipSettings.isBatteryUsageUnrestricted(context), AutoSkipSettings.serviceRequested(context), notifications)
        }

        internal fun refreshConnectedNotification(retryFailed: Boolean = false) {
            val service = bound ?: return
            val refresh = Runnable {
                if (bound === service) {
                    if (retryFailed && !service.recovering && service.engine == null) service.resetRetries()
                    service.refreshKeepAlive()
                }
            }
            if (Looper.myLooper() === Looper.getMainLooper()) refresh.run() else service.main.post(refresh)
        }

        fun refreshRunningNotification(context: Context) {
            if (bound != null) refreshConnectedNotification() else FeatureHub.requestNotificationRefresh(context)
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
