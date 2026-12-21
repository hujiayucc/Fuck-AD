package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import androidx.core.content.edit
import com.hujiayucc.hook.data.Data.prefsBridge
import org.json.JSONArray
import org.json.JSONObject

object AutoSkipSettings {
    private const val KEY_ENABLED = "autoSkipEnabled"
    private const val KEY_USE_SHIZUKU_INPUT = "autoSkipUseShizukuInput"
    private const val KEY_USE_ROOT_INPUT = "autoSkipUseRootInput"
    private const val KEY_APP_MODE = "autoSkipAppMode"
    private const val KEY_ENABLED_PACKAGES = "autoSkipEnabledPackages"
    internal const val MANUALLY_EXCLUDED = "autoSkipManualExclusions"
    private const val KEY_BLOCKED_PACKAGES = "autoSkipBlockedPackages"
    private const val KEY_SERVICE_KEEP_ALIVE = "autoSkipServiceKeepAlive"
    private const val KEY_DAEMON_KEEP_ALIVE = "autoSkipDaemonKeepAlive"
    private const val KEY_DAEMON_LAST_REPAIR_ATTEMPT = "autoSkipDaemonLastRepairAttemptAt"

    // Publish the raw value and parsed set together, including during a service rebind.
    private data class PackageCache(val raw: String, val packages: Set<String>)

    @Volatile private var enabledCache: PackageCache? = null
    @Volatile private var blockedCache: PackageCache? = null

    fun runtimeConfig(context: Context): AutoSkipRuntimeConfig {
        if (!DeviceAccess.allowed) return AutoSkipRuntimeConfig.disabled()
        val prefs = context.prefsBridge
        val appMode = AutoSkipAppMode.fromPreference(prefs.getString(KEY_APP_MODE, null))
        return AutoSkipRuntimeConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            appMode = appMode,
            appPackages = appPackagesFromPrefs(prefs, appMode),
            useShizukuInput = prefs.getBoolean(KEY_USE_SHIZUKU_INPUT, false),
            useRootInput = prefs.getBoolean(KEY_USE_ROOT_INPUT, false),
            ruleDataGeneration = AutoSkipRuleStorage.get(context).read().generation
        )
    }

    fun isEnabled(context: Context): Boolean {
        return context.prefsBridge.getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled && !DeviceAccess.allowed) return
        context.prefsBridge.edit { putBoolean(KEY_ENABLED, enabled) }
        SkipPolicy.changed()
        AutoSkipKeepAliveCoordinator.sync(context)
        AutoSkipAccessibilityService.refreshConnectedNotification()
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(context,
                android.content.ComponentName(context, SkipTile::class.java))
        }.onFailure { android.util.Log.w("AutoSkip", "Could not refresh the Quick Settings tile") }
    }

    fun useShizukuInput(context: Context): Boolean {
        return context.prefsBridge.getBoolean(KEY_USE_SHIZUKU_INPUT, false)
    }

    fun setUseShizukuInput(context: Context, enabled: Boolean) {
        if (enabled && !DeviceAccess.allowed) return
        context.prefsBridge.edit { putBoolean(KEY_USE_SHIZUKU_INPUT, enabled) }
    }

    fun useRootInput(context: Context): Boolean {
        return context.prefsBridge.getBoolean(KEY_USE_ROOT_INPUT, false)
    }

    fun setUseRootInput(context: Context, enabled: Boolean) {
        if (enabled && !DeviceAccess.allowed) return
        context.prefsBridge.edit { putBoolean(KEY_USE_ROOT_INPUT, enabled) }
    }

    fun serviceRequested(context: Context) = context.prefsBridge.getBoolean(KEY_SERVICE_KEEP_ALIVE, true)

    fun serviceKeepAliveEnabled(context: Context): Boolean {
        val configured = serviceRequested(context)
        return serviceKeepAliveCondition(configured, isBatteryUsageUnrestricted(context))
    }

    fun isBatteryUsageUnrestricted(context: Context): Boolean {
        val powerManager = context.getSystemService(PowerManager::class.java)
        return runCatching {
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
    }

    fun setServiceKeepAliveEnabled(context: Context, enabled: Boolean) {
        if (enabled && !DeviceAccess.allowed) return
        context.prefsBridge.edit { putBoolean(KEY_SERVICE_KEEP_ALIVE, enabled) }
    }

    fun daemonKeepAliveEnabled(context: Context): Boolean {
        return context.prefsBridge.getBoolean(KEY_DAEMON_KEEP_ALIVE, false)
    }

    internal fun setDaemonKeepAliveEnabled(context: Context, enabled: Boolean): Boolean {
        if (enabled && !DeviceAccess.allowed) return false
        return context.prefsBridge.edit().putBoolean(KEY_DAEMON_KEEP_ALIVE, enabled).commit()
    }

    fun daemonLastRepairAttemptAt(context: Context): Long {
        return context.prefsBridge.getLong(KEY_DAEMON_LAST_REPAIR_ATTEMPT, 0L)
    }

    fun setDaemonLastRepairAttemptAt(context: Context, timestamp: Long) {
        context.prefsBridge.edit { putLong(KEY_DAEMON_LAST_REPAIR_ATTEMPT, timestamp) }
    }

    fun appMode(context: Context): AutoSkipAppMode {
        return AutoSkipAppMode.fromPreference(context.prefsBridge.getString(KEY_APP_MODE, null))
    }

    fun setAppMode(context: Context, mode: AutoSkipAppMode) {
        if (!DeviceAccess.allowed) return
        context.prefsBridge.edit { putString(KEY_APP_MODE, mode.preferenceValue) }
    }

    fun appPackages(context: Context, mode: AutoSkipAppMode = appMode(context)): Set<String> =
        appPackagesFromPrefs(context.prefsBridge, mode)

    private fun appPackagesFromPrefs(
        prefs: SharedPreferences,
        mode: AutoSkipAppMode
    ): Set<String> {
        return when (mode) {
            AutoSkipAppMode.WHITELIST -> enabledPackagesFromRaw(
                prefs.getString(KEY_ENABLED_PACKAGES, "").orEmpty()
            )
            AutoSkipAppMode.BLACKLIST -> blockedPackagesFromRaw(
                prefs.getString(KEY_BLOCKED_PACKAGES, "").orEmpty()
            )
        }
    }

    fun enabledPackages(context: Context): Set<String> {
        return appPackages(context, AutoSkipAppMode.WHITELIST)
    }

    private fun enabledPackagesFromRaw(raw: String): Set<String> {
        enabledCache?.takeIf { it.raw == raw }?.let { return it.packages }
        return readStringSet(raw).also { enabledCache = PackageCache(raw, it) }
    }

    private fun blockedPackagesFromRaw(raw: String): Set<String> {
        blockedCache?.takeIf { it.raw == raw }?.let { return it.packages }
        return readStringSet(raw).also { blockedCache = PackageCache(raw, it) }
    }

    fun isAppEnabled(context: Context, packageName: String): Boolean {
        val mode = appMode(context)
        return shouldProcessApp(mode, appPackages(context, mode), packageName)
    }

    fun setAppListed(context: Context, mode: AutoSkipAppMode, packageName: String, listed: Boolean) {
        setAppListed(context.prefsBridge, mode, packageName, listed)
    }

    @Synchronized
    internal fun setAppListed(
        prefs: SharedPreferences,
        mode: AutoSkipAppMode,
        packageName: String,
        listed: Boolean
    ) {
        check(DeviceAccess.allowed)
        val packages = appPackagesFromPrefs(prefs, mode).toMutableSet()
        if (listed) packages.add(packageName) else packages.remove(packageName)
        val key = when (mode) {
            AutoSkipAppMode.WHITELIST -> KEY_ENABLED_PACKAGES
            AutoSkipAppMode.BLACKLIST -> KEY_BLOCKED_PACKAGES
        }
        prefs.edit {
            putString(key, JSONArray(packages.sorted()).toString())
            if (mode == AutoSkipAppMode.WHITELIST) {
                val excluded = readStringSet(prefs.getString(MANUALLY_EXCLUDED,null)).toMutableSet()
                if (listed) excluded.remove(packageName) else excluded.add(packageName)
                putString(MANUALLY_EXCLUDED, JSONArray(excluded.sorted()).toString())
            }
        }
    }

    fun setAppEnabled(context: Context, packageName: String, enabled: Boolean) {
        setAppListed(context, AutoSkipAppMode.WHITELIST, packageName, enabled)
    }

    @Synchronized
    fun addEnabledPackages(context: Context, packageNames: Iterable<String>): Int {
        if (!DeviceAccess.allowed) return 0
        val prefs = context.prefsBridge
        val packages = appPackagesFromPrefs(prefs, AutoSkipAppMode.WHITELIST).toMutableSet()
        val beforeSize = packages.size
        val excluded = readStringSet(prefs.getString(MANUALLY_EXCLUDED,null))
        packageNames.map { it.trim() }
            .filter { it.isNotEmpty() && it !in excluded }
            .forEach { packages.add(it) }
        if (packages.size != beforeSize) {
            prefs.edit { putString(KEY_ENABLED_PACKAGES, JSONArray(packages.sorted()).toString()) }
        }
        return packages.size - beforeSize
    }

    fun setRuleEnabled(context: Context, ruleId: String, enabled: Boolean) {
        check(DeviceAccess.allowed)
        AutoSkipRuleStorage.get(context).update { data ->
            val disabled = if (enabled) data.disabled - ruleId else data.disabled + ruleId
            if (data.disabled == disabled) data else data.copy(disabled = disabled)
        }
    }

    fun hitLogs(context: Context) = AutoSkipHitLogStore.hitLogs(context)

    fun recordHit(context: Context, log: AutoSkipHitLog) = AutoSkipHitLogStore.recordHit(context, log)

    fun clearHitLogs(context: Context) = AutoSkipHitLogStore.clearHitLogs(context)

    private fun readStringSet(json: String?): Set<String> {
        if (json.isNullOrBlank()) return emptySet()
        return runCatching {
            val arr = JSONArray(json)
            LinkedHashSet<String>().apply {
                for (index in 0 until arr.length()) {
                    val value = arr.optString(index)
                    if (value.isNotBlank()) add(value)
                }
            }.toSet()
        }.getOrDefault(emptySet())
    }

}

enum class AutoSkipAppMode(val preferenceValue: String) {
    WHITELIST("whitelist"),
    BLACKLIST("blacklist");

    companion object {
        fun fromPreference(value: String?): AutoSkipAppMode {
            return if (value == BLACKLIST.preferenceValue) BLACKLIST else WHITELIST
        }
    }
}

internal fun shouldProcessApp(
    mode: AutoSkipAppMode,
    appPackages: Set<String>,
    packageName: String
): Boolean {
    if (packageName.isBlank()) return false
    return when (mode) {
        AutoSkipAppMode.WHITELIST -> appPackages.contains(packageName)
        AutoSkipAppMode.BLACKLIST -> !appPackages.contains(packageName)
    }
}

data class AutoSkipRuntimeConfig(
    val enabled: Boolean,
    val appMode: AutoSkipAppMode,
    val appPackages: Set<String>,
    val useShizukuInput: Boolean,
    val useRootInput: Boolean,
    val ruleDataGeneration: Long
) {
    fun shouldProcess(packageName: String): Boolean {
        return enabled && shouldProcessApp(appMode, appPackages, packageName)
    }

    companion object {
        fun disabled() = AutoSkipRuntimeConfig(
            enabled = false,
            appMode = AutoSkipAppMode.WHITELIST,
            appPackages = emptySet(),
            useShizukuInput = false,
            useRootInput = false,
            ruleDataGeneration = 0L
        )
    }
}

internal fun serviceKeepAliveCondition(configured: Boolean, unrestricted: Boolean): Boolean {
    return configured && unrestricted
}

data class AutoSkipHitLog @JvmOverloads constructor(
    val time: Long,
    val packageName: String,
    val activity: String,
    val ruleId: String,
    val ruleName: String,
    val executor: String,
    val x: Int,
    val y: Int,
    val result: String,
    val sourceId: String = "",
    val sourceName: String = ""
) {
    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("time", time)
            put("packageName", packageName)
            put("activity", activity)
            put("ruleId", ruleId)
            put("ruleName", ruleName)
            put("executor", executor)
            put("x", x)
            put("y", y)
            put("result", result)
            if (sourceId.isNotBlank()) put("sourceId", sourceId)
            if (sourceName.isNotBlank()) put("sourceName", sourceName)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): AutoSkipHitLog? {
            val ruleId = obj.optString("ruleId")
            if (ruleId.isBlank()) return null
            return AutoSkipHitLog(
                time = obj.optLong("time", 0L),
                packageName = obj.optString("packageName"),
                activity = obj.optString("activity"),
                ruleId = ruleId,
                ruleName = obj.optString("ruleName", ruleId),
                executor = obj.optString("executor"),
                x = obj.optInt("x"),
                y = obj.optInt("y"),
                result = obj.optString("result"),
                sourceId = obj.optString("sourceId"),
                sourceName = obj.optString("sourceName")
            )
        }
    }
}
