package com.hujiayucc.hook.ui.dashboard

import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.author.access.AccessUi

import android.content.ComponentName
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.R
import com.hujiayucc.hook.autoskip.AutoSkipAccessibilityService
import com.hujiayucc.hook.autoskip.AutoSkipHealth
import com.hujiayucc.hook.autoskip.DaemonDiagnostics
import com.hujiayucc.hook.autoskip.FeatureHub
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.ui.activity.MainActivity
import com.hujiayucc.hook.ui.activity.RecentTaskController
import com.hujiayucc.hook.utils.LanguageUtils
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.util.Locale

internal class DashboardPanels(private val host: MainActivity, private val online: DashboardOnline) {
    private val prefs get() = DashboardSettings.preferences(host)
    private var panel: AlertDialog? = null
    private var canCheckUpdate = true
    private var signOut: (() -> Unit)? = null
    private var updateRow: ProfileRow? = null
    private var versionLabel: TextView? = null
    private var latestLabel: TextView? = null
    private var availableVersion: UpdateVersion? = null

    var rankingApps: Map<String, RankingApp> = emptyMap()

    fun renderHome(content: LinearLayout, snapshot: JSONObject?) {
        content.removeAllViews()
        content.homeOverview(host, snapshot, rankingApps, ::health)
    }

    fun renderRules(content: LinearLayout, snapshot: JSONObject?) {
        content.removeAllViews()
        content.ruleOverview(host, snapshot)
    }

    fun renderAccount(content: LinearLayout, signedIn: Boolean, unread: Int, onlineAvailable: Boolean?) {
        content.removeAllViews()
        canCheckUpdate = onlineAvailable != false
        val account = ProfileAccount(host)
        var showOnline = false
        online.accountUi.renderStatus(account, signedIn, onlineAvailable, host::dashboardSignIn, host::dashboardSignOut) {
            showOnline = true
        }
        if ((signOut != null) != (account.signOut != null)) dismissProfilePanel()
        signOut = account.signOut
        updateRow?.applyUpdateAvailability()
        with(content) {
            dashboardGroup {
                addView(account)
                if (onlineAvailable == false) {
                    text(host.getString(R.string.dashboard_service_unavailable)).apply {
                        setPadding(host.dp(18), 0, host.dp(18), host.dp(14))
                    }
                }
            }
            if (showOnline) dashboardGroup {
                addView(ProfileRow(host, R.string.dashboard_messages, R.drawable.dashboard_ic_messages,
                    unread = unread, onClick = online::messages))
                profileDivider(56)
                addView(ProfileRow(host, R.string.dashboard_requests, R.drawable.dashboard_ic_requests,
                    onClick = online::chooseRequests))
            }
            dashboardGroup {
                addView(ProfileRow(host, R.string.dashboard_settings, R.drawable.dashboard_ic_settings, onClick = ::settings))
                profileDivider(56)
                val row = ProfileRow(host, R.string.dashboard_updates, R.drawable.dashboard_ic_updates,
                    detail = BuildConfig.VERSION_NAME, onClick = ::updates)
                addView(row)
                versionLabel = row.subtitle
                showUpdate(availableVersion)
            }
        }
    }

    fun dismissProfilePanel() {
        panel?.dismiss()
        panel = null
        updateRow = null
        latestLabel = null
    }

    private fun showPanel(@StringRes title: Int, render: LinearLayout.() -> Unit) {
        dismissProfilePanel()
        val column = host.dashboardColumn().apply(render)
        val dialog = MaterialAlertDialogBuilder(host)
            .setTitle(title)
            .setView(host.dashboardScroll(column))
            .setPositiveButton(R.string.close, null)
            .create()
        showProfileDialog(dialog)
    }

    private fun showProfileDialog(dialog: AlertDialog) {
        panel = dialog
        dialog.setOnDismissListener {
            if (panel === dialog) {
                panel = null
                updateRow = null
                latestLabel = null
            }
        }
        dialog.show()
    }

    private fun LinearLayout.option(
        @StringRes title: Int, detail: String = "", warning: Boolean = false, action: () -> Unit
    ): ProfileRow {
        val row = ProfileRow(host, title, detail = detail, warning = warning) {
            dismissProfilePanel()
            action()
        }
        addView(row)
        return row
    }

    private fun settings() = showPanel(R.string.dashboard_settings) {
        val mode = when (prefs.getInt("appearance", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)) {
            AppCompatDelegate.MODE_NIGHT_YES -> R.string.dashboard_theme_dark
            AppCompatDelegate.MODE_NIGHT_NO -> R.string.dashboard_theme_light
            else -> R.string.dashboard_theme_system
        }
        option(R.string.dashboard_appearance, host.getString(mode), action = ::appearance)
        option(R.string.languages_settings, action = ::language)
        option(R.string.dashboard_backup) { FeatureHub.openBackup(host) }
        option(R.string.dashboard_privacy, action = ::privacy)
        profileDivider()
        option(R.string.dashboard_health, action = ::health)
        option(R.string.dashboard_debug_logs, action = ::debugLogs)
        option(R.string.dashboard_visibility, action = host::dashboardAppPermission)
        option(R.string.dashboard_onboarding_title) { onboarding(false) }
        if (signOut != null) {
            profileDivider()
            option(AuthorR.string.dashboard_signout, warning = true) {
                val confirm = MaterialAlertDialogBuilder(host)
                    .setMessage(R.string.dashboard_signout_confirm)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(AuthorR.string.dashboard_signout) { _, _ -> signOut?.invoke() }
                    .create()
                showProfileDialog(confirm)
            }
        }
    }

    fun showUpdate(version: UpdateVersion?) {
        availableVersion = version
        versionLabel?.apply {
            updateDot(version)
            contentDescription = version?.let {
                "$text, " + host.getString(R.string.dashboard_find_update, it.name, it.code)
            }
        }
        latestLabel?.apply {
            visibility = if (version == null) android.view.View.GONE else android.view.View.VISIBLE
            text = version?.let { host.getString(R.string.dashboard_latest_version, it.name, it.code) }
            updateDot(version)
        }
    }

    private fun updates() = showPanel(R.string.dashboard_updates) {
        text(host.getString(R.string.main_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString()))
            .setPadding(host.dp(18), host.dp(8), host.dp(18), host.dp(8))
        latestLabel = text("").apply { setPadding(host.dp(18), 0, host.dp(18), host.dp(8)) }
        showUpdate(availableVersion)
        val channel = if (DashboardSettings.channel(host) == "beta") R.string.dashboard_channel_beta
            else R.string.dashboard_channel_stable
        option(R.string.dashboard_channel, host.getString(channel), action = ::releaseChannel)
        updateRow = option(R.string.dashboard_check_update, action = host::dashboardCheckUpdate)
            .apply { applyUpdateAvailability() }
    }

    private fun ProfileRow.applyUpdateAvailability() {
        isEnabled = canCheckUpdate
        alpha = if (canCheckUpdate) 1f else 0.45f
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
            host.dashboardChannelChanged()
            dialog.dismiss()
        }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun language() {
        val locales = listOf(null, Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE, Locale.TRADITIONAL_CHINESE)
        val labels = listOf(R.string.system_language, R.string.english, R.string.chinese, R.string.chinese_tr)
        val language = host.prefsBridge.getString("language", "system")
        val selected = locales.indexOfFirst { it?.toLanguageTag() == language }.coerceAtLeast(0)
        val dialog = MaterialAlertDialogBuilder(host).setTitle(R.string.languages_settings)
            .setSingleChoiceItems(labels.map(host::getString).toTypedArray(), selected) { dialog, index ->
                dialog.dismiss()
                val locale = locales[index]
                host.prefsBridge.edit(commit = true) { putString("language", locale?.toLanguageTag() ?: "system") }
                if (locale == null) LanguageUtils.resetToSystemLanguage(host)
                else LanguageUtils.setAppLanguage(host, locale)
            }
            .setNegativeButton(R.string.cancel, null).create()
        showProfileDialog(dialog)
    }

    private fun LinearLayout.toggle(@StringRes label: Int, checked: Boolean, save: (Boolean) -> Unit) {
        addView(MaterialSwitch(host).apply {
            setText(label)
            minimumHeight = host.dp(48)
            switchPadding = host.dp(12)
            isChecked = checked
            setOnCheckedChangeListener { _, enabled -> save(enabled) }
        })
    }

    private fun debugLogs() = showPanel(R.string.dashboard_debug_logs) {
        setPadding(host.dp(20), 0, host.dp(20), host.dp(8))
        for ((label, key) in listOf(
            R.string.menu_click_info to "clickInfo",
            R.string.menu_stack_track to "stackTrack",
            R.string.error_log to "errorLog"
        )) {
            toggle(label, host.prefsBridge.getBoolean(key, false)) { enabled ->
                host.prefsBridge.edit { putBoolean(key, enabled) }
            }
        }
    }

    private fun privacy() = showPanel(R.string.dashboard_privacy) {
        setPadding(host.dp(20), 0, host.dp(20), host.dp(8))
        toggle(R.string.menu_hide_from_recents, RecentTaskController.isHideFromRecentsEnabled(host)) {
            RecentTaskController.setHideFromRecentsEnabled(host, it)
        }
        toggle(R.string.dashboard_push_alerts, prefs.getBoolean("message_notifications", true)) { enabled ->
            prefs.edit { putBoolean("message_notifications", enabled) }
            if (enabled) host.dashboardRequestNotifications() else host.dashboardClearNotifications()
        }
        toggle(R.string.dashboard_telemetry, prefs.getBoolean("telemetry_enabled", false)) { enabled ->
            prefs.edit { putBoolean("telemetry_enabled", enabled) }
            if (enabled) host.dashboardReportVersion()
        }
        text(host.getString(R.string.dashboard_telemetry_info))
        action(R.string.dashboard_local_data) { FeatureHub.openPrivacy(host) }
        action(R.string.dashboard_report, ::health)
    }

    private fun health() = host.dashboardOperation(work = {
        val context = host.applicationContext
        val state = AutoSkipHealth.read(context)
        val expected = ComponentName(context, AutoSkipAccessibilityService::class.java)
        val live = com.hujiayucc.hook.autoskip.KeepAliveState.read(context)
        val configured = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1 &&
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == expected }
        val power = context.getSystemService(PowerManager::class.java)
        listOfNotNull(
            R.string.dashboard_health_framework to host.dashboardFrameworkConnected(),
            R.string.dashboard_health_permission to configured,
            live?.let { R.string.dashboard_health_service to it.bound },
            if (live?.ready == true && (live.requested && live.battery ||
                    AutoSkipHealth.freshWindow(context) == AutoSkipHealth.DAEMON_FRESH_WINDOW_MS))
                R.string.dashboard_health_heartbeat to AutoSkipHealth.hasFreshHeartbeat(state, System.currentTimeMillis(), AutoSkipHealth.freshWindow(context)) else null,
            R.string.dashboard_health_shizuku to runCatching { Shizuku.pingBinder() }.getOrDefault(false),
            R.string.dashboard_health_root to ROOT_EXECUTABLES.any { File(it).canExecute() },
            R.string.dashboard_health_battery to (power?.isIgnoringBatteryOptimizations(context.packageName) == true),
            R.string.dashboard_health_error_none to (state?.lastError.isNullOrBlank())
        ) to DaemonDiagnostics.read(context, live)
    }) { (checks, daemon) ->
        val body = host.dashboardColumn().apply {
            setPadding(host.dp(20), 0, host.dp(20), host.dp(12))
            text(host.getString(R.string.main_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString()))
            text(daemon.details)
            action(R.string.watch_logs) { FeatureHub.openDaemonLogs(host) }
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
            .setNeutralButton(R.string.dashboard_report) { _, _ -> previewReport(checks, daemon.details) }
            .setPositiveButton(R.string.close, null).show()
    }

    private fun previewReport(checks: List<Pair<Int, Boolean>>, daemon: String) {
        val report = buildString {
            appendLine("Fuck AD ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android API ${android.os.Build.VERSION.SDK_INT}")
            appendLine(daemon)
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
