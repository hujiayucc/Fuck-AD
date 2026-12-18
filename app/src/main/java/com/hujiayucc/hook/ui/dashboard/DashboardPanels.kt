package com.hujiayucc.hook.ui.dashboard

import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.author.access.AccessUi

import android.content.ComponentName
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.R
import com.hujiayucc.hook.autoskip.AutoSkipAccessibilityService
import com.hujiayucc.hook.autoskip.AutoSkipHealth
import com.hujiayucc.hook.autoskip.FeatureHub
import com.hujiayucc.hook.ui.activity.MainActivity
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.text.DateFormat
import java.util.Date

internal class DashboardPanels(private val host: MainActivity, private val online: DashboardOnline) {
    private val prefs get() = DashboardSettings.preferences(host)
    private val date = DateFormat.getTimeInstance(DateFormat.SHORT)

    fun renderHome(content: LinearLayout, snapshot: JSONObject?) {
        content.removeAllViews()
        with(content) {
            card(R.string.dashboard_auto) {
                val status = when {
                    !DeviceAccess.allowed -> AuthorR.string.access_inactive
                    snapshot == null -> R.string.dashboard_loading
                    !snapshot.optBoolean("enabled") -> R.string.dashboard_inactive
                    snapshot.optBoolean("paused") -> R.string.dashboard_paused
                    else -> R.string.dashboard_active
                }
                text(host.getString(status))
                action(AccessUi.lockedLabel(host, R.string.dashboard_pause)) {
                    if (AccessUi.require(host)) FeatureHub.showPause(host)
                }
                action(R.string.dashboard_health, ::health)
            }
            card(R.string.dashboard_summary) {
                if (snapshot == null) {
                    text(host.getString(R.string.dashboard_loading))
                    return@card
                }
                if (!snapshot.optBoolean("statsEnabled", true)) {
                    text(host.getString(R.string.dashboard_stats_off))
                    action(R.string.dashboard_privacy) { FeatureHub.openPrivacy(host) }
                    return@card
                }
                text(host.getString(
                    R.string.dashboard_counts, host.getString(R.string.dashboard_auto),
                    snapshot.optLong("today"), snapshot.optLong("total")
                ))
                if (snapshot.optBoolean("moduleAvailable")) {
                    text(host.getString(
                        R.string.dashboard_counts, host.getString(R.string.dashboard_module),
                        snapshot.optLong("moduleToday"), snapshot.optLong("moduleTotal")
                    ))
                } else text(host.getString(R.string.dashboard_module_unavailable))
                text(host.getString(R.string.dashboard_week), prominent = true)
                text(host.getString(R.string.dashboard_auto))
                addView(DashboardWeekChart(host, R.string.dashboard_auto, snapshot.optJSONArray("week")))
                if (snapshot.optBoolean("moduleAvailable")) {
                    text(host.getString(R.string.dashboard_module))
                    addView(DashboardWeekChart(host, R.string.dashboard_module, snapshot.optJSONArray("moduleWeek")))
                }
                ranking(snapshot, "ranking", R.string.dashboard_rank)
                ranking(snapshot, "moduleRanking", R.string.dashboard_module_rank)
            }
            card(R.string.dashboard_activity) {
                val items = snapshot?.optJSONArray("recent")
                if (items == null || items.length() == 0) text(host.getString(R.string.dashboard_empty))
                else for (index in 0 until minOf(items.length(), 3)) {
                    val record = items.optJSONObject(index) ?: continue
                    val time = record.optLong("time")
                    val label = record.optString("ruleName").ifBlank { record.optString("packageName") }
                    val result = record.optString("result")
                    text(listOf(date.format(Date(time)), label, result).filter(String::isNotBlank).joinToString(" · "))
                }
                action(R.string.auto_skip_hit_logs) { FeatureHub.openLogs(host) }
            }
        }
    }

    private fun LinearLayout.ranking(snapshot: JSONObject, key: String, title: Int) {
        val items = snapshot.optJSONArray(key) ?: return
        if (items.length() == 0) return
        text(host.getString(title), prominent = true)
        for (index in 0 until minOf(items.length(), 5)) {
            val item = items.optJSONObject(index) ?: continue
            text(host.getString(R.string.dashboard_count_app, item.optString("packageName"), item.optLong("count")))
        }
    }

    fun renderRules(content: LinearLayout, snapshot: JSONObject?) {
        content.removeAllViews()
        with(content) {
            card(R.string.auto_skip_rules) {
                if (!DeviceAccess.allowed) text(host.getString(AuthorR.string.access_hint))
                snapshot?.let { text(host.getString(R.string.dashboard_rules_summary, it.optInt("rules"), it.optInt("sources"))) }
                action(R.string.auto_skip_rules, host::dashboardOpenRules)
                action(R.string.dashboard_subscriptions) { FeatureHub.openSubscriptions(host) }
                action(R.string.auto_skip_hit_logs) { FeatureHub.openLogs(host) }
            }
        }
    }

    fun renderAccount(content: LinearLayout, signedIn: Boolean, unread: Int, onlineAvailable: Boolean?) {
        content.removeAllViews()
        with(content) {
            card(AuthorR.string.dashboard_account_status) {
                if (onlineAvailable == false) text(host.getString(R.string.dashboard_service_unavailable))
                online.accountUi.renderStatus(
                    this, signedIn, onlineAvailable, host::dashboardSignIn, host::dashboardSignOut
                ) {
                    action(R.string.dashboard_requests, online::chooseRequests)
                    val messageLabel = if (unread > 0) host.resources.getQuantityString(R.plurals.dashboard_unread_count, unread, unread)
                        else host.getString(R.string.dashboard_messages)
                    action(messageLabel, online::messages)
                }
            }
            card(R.string.dashboard_settings) {
                action(R.string.dashboard_backup) { FeatureHub.openBackup(host) }
                action(R.string.dashboard_privacy) { privacy() }
                action(R.string.dashboard_appearance, ::appearance)
                action(R.string.dashboard_health, ::health)
                action(R.string.dashboard_visibility, host::dashboardAppPermission)
                action(R.string.dashboard_onboarding_title) { onboarding(false) }
            }
            card(R.string.dashboard_updates) {
                text(host.getString(R.string.main_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString()))
                action(R.string.dashboard_channel, ::releaseChannel)
                action(R.string.dashboard_check_update, host::dashboardCheckUpdate).isEnabled = onlineAvailable != false
            }
        }
    }

    fun onboarding(first: Boolean, completed: () -> Unit = {}) {
        if (first && prefs.getBoolean("onboarding_seen", false)) {
            completed()
            return
        }
        val dialog = MaterialAlertDialogBuilder(host)
            .setTitle(R.string.dashboard_onboarding_title)
            .setMessage(R.string.dashboard_onboarding_message)
            .setPositiveButton(R.string.dashboard_visibility) { _, _ -> host.dashboardAppPermission() }
            .setNeutralButton(R.string.auto_skip_open_accessibility_settings) { _, _ -> openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
            .setNegativeButton(R.string.dashboard_onboarding_skip, null)
            .create()
        dialog.setOnDismissListener {
            if (first) prefs.edit { putBoolean("onboarding_seen", true) }
            completed()
        }
        dialog.show()
    }

    private fun appearance() {
        val labels = intArrayOf(R.string.dashboard_theme_system, R.string.dashboard_theme_light, R.string.dashboard_theme_dark)
        val modes = intArrayOf(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)
        val current = prefs.getInt("appearance", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_appearance)
            .setSingleChoiceItems(labels.map(host::getString).toTypedArray(), modes.indexOf(current)) { dialog, selected ->
                dialog.dismiss()
                DashboardSettings.saveTheme(host, modes[selected])
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun releaseChannel() {
        val names = intArrayOf(R.string.dashboard_channel_stable, R.string.dashboard_channel_beta)
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_channel).setSingleChoiceItems(
            names.map(host::getString).toTypedArray(), if (DashboardSettings.channel(host) == "beta") 1 else 0
        ) { dialog, option ->
            DashboardSettings.updateChannel(host, if (option == 1) "beta" else "stable")
            dialog.dismiss()
        }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun privacy() {
        val layout = host.dashboardColumn().apply {
            setPadding(host.dp(20), 0, host.dp(20), host.dp(8))
            text(host.getString(R.string.dashboard_telemetry_info))
            addView(com.google.android.material.materialswitch.MaterialSwitch(host).apply {
                setText(R.string.dashboard_telemetry)
                isChecked = prefs.getBoolean("telemetry_enabled", false)
                setOnCheckedChangeListener { _, enabled ->
                    prefs.edit { putBoolean("telemetry_enabled", enabled) }
                    if (enabled) host.dashboardReportVersion()
                }
            })
            addView(com.google.android.material.materialswitch.MaterialSwitch(host).apply {
                setText(R.string.dashboard_push_alerts)
                isChecked = prefs.getBoolean("message_notifications", true)
                setOnCheckedChangeListener { _, enabled ->
                    prefs.edit { putBoolean("message_notifications", enabled) }
                    if (enabled) host.dashboardRequestNotifications() else host.dashboardClearNotifications()
                }
            })
            action(R.string.dashboard_local_data) { FeatureHub.openPrivacy(host) }
            action(R.string.dashboard_report, ::health)
        }
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_privacy)
            .setView(layout).setPositiveButton(R.string.close, null).show()
    }

    private fun health() = host.dashboardOperation(work = {
        val context = host.applicationContext
        val state = AutoSkipHealth.read(context)
        val expected = ComponentName(context, AutoSkipAccessibilityService::class.java)
        val configured = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == expected }
        val power = context.getSystemService(PowerManager::class.java)
        listOf(
            R.string.dashboard_health_framework to host.dashboardFrameworkConnected(),
            R.string.dashboard_health_permission to configured,
            R.string.dashboard_health_service to (state?.serviceConnected == true),
            R.string.dashboard_health_heartbeat to AutoSkipHealth.hasFreshHeartbeat(state, System.currentTimeMillis(), AutoSkipHealth.HEARTBEAT_FRESH_WINDOW_MS),
            R.string.dashboard_health_shizuku to runCatching { Shizuku.pingBinder() }.getOrDefault(false),
            R.string.dashboard_health_root to ROOT_EXECUTABLES.any { File(it).canExecute() },
            R.string.dashboard_health_battery to (power?.isIgnoringBatteryOptimizations(context.packageName) == true),
            R.string.dashboard_health_error_none to (state?.lastError.isNullOrBlank() && state?.lastDisconnectReason.isNullOrBlank())
        )
    }) { checks ->
        val body = host.dashboardColumn().apply {
            setPadding(host.dp(20), 0, host.dp(20), host.dp(12))
            text(host.getString(R.string.main_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString()))
            checks.forEach { (label, ok) ->
                val template = if (label == R.string.dashboard_health_error_none) {
                    if (ok) R.string.dashboard_health_error_none else R.string.dashboard_health_error_present
                } else if (ok) R.string.dashboard_health_yes else R.string.dashboard_health_no
                text(if (label == R.string.dashboard_health_error_none) host.getString(template) else host.getString(template, host.getString(label)))
            }
            action(R.string.auto_skip_open_accessibility_settings) { openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
            action(R.string.dashboard_battery_settings) { openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }
            action(R.string.dashboard_visibility, host::dashboardAppPermission)
        }
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_health)
            .setView(host.dashboardScroll(body))
            .setNeutralButton(R.string.dashboard_report) { _, _ -> previewReport(checks) }
            .setPositiveButton(R.string.close, null).show()
    }

    private fun previewReport(checks: List<Pair<Int, Boolean>>) {
        val report = buildString {
            appendLine("Fuck AD ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android API ${android.os.Build.VERSION.SDK_INT}")
            checks.forEach { (label, value) ->
                if (label == R.string.dashboard_health_error_none) {
                    appendLine(host.getString(if (value) label else R.string.dashboard_health_error_present))
                } else {
                    appendLine(host.getString(
                        if (value) R.string.dashboard_health_yes else R.string.dashboard_health_no, host.getString(label)
                    ))
                }
            }
        }
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_report)
            .setMessage(report)
            .setNegativeButton(R.string.close, null)
            .setPositiveButton(R.string.dashboard_share_report) { _, _ ->
                host.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, report)
                }, host.getString(R.string.dashboard_share_report)))
            }.show()
    }

    private fun openSettings(action: String) {
        runCatching { host.startActivity(Intent(action)) }
            .onFailure { host.dashboardToast(R.string.settings_open_failed) }
    }

    companion object {
        private val ROOT_EXECUTABLES = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su") +
            System.getenv("PATH").orEmpty().split(':').filter(String::isNotEmpty).map { "$it/su" }
    }
}
