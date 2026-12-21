package com.hujiayucc.hook.ui.activity

import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.observeAccess

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.view.View
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.content.SharedPreferences
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.autoskip.AutoSkipAccessibilityService
import com.hujiayucc.hook.autoskip.AutoSkipAppMode
import com.hujiayucc.hook.autoskip.AutoSkipDaemonManager
import com.hujiayucc.hook.autoskip.AutoSkipHealth
import com.hujiayucc.hook.autoskip.FeatureHub
import com.hujiayucc.hook.autoskip.AutoSkipRule
import com.hujiayucc.hook.autoskip.AutoSkipRuleRepository
import com.hujiayucc.hook.autoskip.AutoSkipRuleSource
import com.hujiayucc.hook.autoskip.AutoSkipRuleSourceConfig
import com.hujiayucc.hook.autoskip.AutoSkipRuleStats
import com.hujiayucc.hook.autoskip.AutoSkipSettings
import com.hujiayucc.hook.autoskip.AutoSkipUpdateResult
import com.hujiayucc.hook.autoskip.shouldAutoRepairDaemon
import com.hujiayucc.hook.utils.PrivilegedPermissionGrantor
import com.hujiayucc.hook.databinding.ActivityAutoSkipRulesBinding
import com.hujiayucc.hook.databinding.DialogAutoSkipRuleEditorBinding
import com.hujiayucc.hook.databinding.DialogAutoSkipRuleImportBinding
import com.hujiayucc.hook.ui.adapter.AutoSkipRuleAdapter
import io.github.libxposed.service.XposedService
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.disposables.SerialDisposable
import io.reactivex.rxjava3.schedulers.Schedulers
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class AutoSkipRulesActivity : BaseActivity<ActivityAutoSkipRulesBinding>() {
    private lateinit var binding: ActivityAutoSkipRulesBinding
    private lateinit var repository: AutoSkipRuleRepository
    private lateinit var adapter: AutoSkipRuleAdapter
    private val disposables = CompositeDisposable()
    private val importDialogs = mutableSetOf<AlertDialog>()
    private val ruleFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::previewLocalRuleFile)
    }
    private lateinit var boundPreferences: SharedPreferences
    private var filter = RuleFilter.ALL
    private var searchQuery = ""
    private var autoEnableAccessibilityInProgress = false
    private var notificationPermissionRequestInProgress = false
    private var refreshingSwitches = false
    private var keepAliveSwitchUpdateInProgress = false
    private var serviceKeepAliveRequestPending = false
    private var daemonRepairInProgress = false
    private var refreshRulesRequestId = 0
    private var filterRulesRequestId = 0
    private var allRules: List<AutoSkipRule> = emptyList()
    private var displayedSources: List<AutoSkipRuleSourceConfig> = emptyList()
    private var ruleStats: AutoSkipRuleStats? = null
    private var reloadRulesDisposable: Disposable? = null
    private var filterRulesDisposable: Disposable? = null
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedPermissionGrantor.SHIZUKU_PERMISSION_REQUEST_CODE && autoEnableAccessibilityInProgress) {
            runOnUiThread {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    runAutoEnableAccessibilityService()
                } else {
                    autoEnableAccessibilityInProgress = false
                    Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_failed, Toast.LENGTH_LONG).show()
                    refreshRules()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAutoSkipRulesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        boundPreferences = prefsBridge
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        repository = AutoSkipRuleRepository(this)
        adapter = AutoSkipRuleAdapter(
            rules = emptyList(),
            onRuleEnabledChanged = { rule, enabled ->
                runBackgroundTask { AutoSkipSettings.setRuleEnabled(this, rule.id, enabled) }
            },
            onRuleClicked = { rule -> showRuleDetail(rule) }
        )
        binding.ruleList.layoutManager = LinearLayoutManager(this)
        binding.ruleList.itemAnimator = null
        binding.ruleList.adapter = adapter
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        setupSwitches()
        setupFilters()
        observeAccess {
            invalidateOptionsMenu()
            listOf(binding.autoSkipSwitch, binding.rootSwitch, binding.shizukuSwitch,
                binding.serviceKeepAliveSwitch, binding.daemonKeepAliveSwitch).forEach { AccessUi.mark(it) }
            binding.appModeInputLayout.hint = AccessUi.lockedLabel(this, R.string.auto_skip_app_mode)
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
            refreshKeepAliveStatus()
            ruleStats?.let(::updateAccessibilityStatusAndStats)
            if (DeviceAccess.allowed && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                refreshAuthorizedServices()
            }
        }
    }

    private val restrictedItems = setOf(
        R.id.menu_update_rules, R.id.menu_add_subscription, R.id.menu_import_rules
    )

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_auto_skip_rules, menu)
        if (!DeviceAccess.allowed) restrictedItems.forEach { id ->
            menu.findItem(id)?.let { item ->
                item.title = getString(AuthorR.string.access_locked_format, item.title)
                if (item.icon != null) item.setIcon(AuthorR.drawable.ic_access_lock)
            }
        }
        val searchItem = menu.findItem(R.id.menu_search_rules)
        bindSearchBack(searchItem)
        val searchView = searchItem.actionView as? SearchView
        searchView?.queryHint = getString(R.string.auto_skip_search_rules_hint)
        searchView?.setQuery(searchQuery, false)
        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchQuery = query.orEmpty().trim()
                filterRules()
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                searchQuery = newText.orEmpty().trim()
                filterRules()
                return true
            }
        })
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId in restrictedItems && !AccessUi.require(this)) return true
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            R.id.menu_subscription_center -> {
                FeatureHub.openSubscriptions(this)
                true
            }
            R.id.menu_update_rules -> {
                updateRules()
                true
            }
            R.id.menu_open_accessibility -> {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                true
            }
            R.id.menu_app_switches -> {
                preparePreviousPagePreview(AutoSkipAppListActivity::class.java)
                startActivity(Intent(this, AutoSkipAppListActivity::class.java))
                true
            }
            R.id.menu_add_subscription -> {
                showAddSourceDialog()
                true
            }
            R.id.menu_manage_subscriptions -> {
                showManageSourcesDialog()
                true
            }
            R.id.menu_import_rules -> {
                showRuleImportOptions()
                true
            }
            R.id.menu_export_rules -> {
                showExportRulesDialog()
                true
            }
            R.id.menu_clear_rule_cache -> {
                confirmClearCache()
                true
            }
            R.id.menu_hit_logs -> {
                FeatureHub.openLogs(this)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        if (serviceKeepAliveRequestPending && DeviceAccess.allowed) {
            serviceKeepAliveRequestPending = false
            AutoSkipSettings.setServiceKeepAliveEnabled(
                this,
                AutoSkipSettings.isBatteryUsageUnrestricted(this)
            )
        }
        refreshServiceKeepAliveSwitch()
        refreshAppModeSelection()
        if (DeviceAccess.allowed) refreshAuthorizedServices()
        refreshKeepAliveStatus()
        ruleStats?.let { stats -> updateAccessibilityStatusAndStats(stats) } ?: refreshRules()
    }

    private fun refreshAuthorizedServices() {
        val autoSkipEnabled = AutoSkipSettings.isEnabled(this)
        val accessibilityConfigured = isAccessibilityServiceConfigured()
        val accessibilityRunning = isAccessibilityServiceRunning()
        val canShowNotification = if (autoSkipEnabled || accessibilityConfigured) {
            requestNotificationPermissionIfNeeded()
        } else {
            false
        }
        if (autoSkipEnabled && !accessibilityRunning) {
            autoEnableAccessibilityServiceIfNeeded()
        }
        if (accessibilityRunning && canShowNotification) {
            AutoSkipAccessibilityService.refreshRunningNotification(this)
        }
        repairDaemonIfStatusMissing()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS) {
            notificationPermissionRequestInProgress = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && isAccessibilityServiceRunning()) {
                AutoSkipAccessibilityService.refreshRunningNotification(this)
            }
        }
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        disposables.clear()
        importDialogs.toList().forEach { it.dismiss() }
        importDialogs.clear()
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        super.onServiceStateChanged(service)
        val current = prefsBridge
        if (boundPreferences === current) return
        boundPreferences = current
        refreshSwitches()
        refreshAppModeSelection()
        refreshKeepAliveStatus()
        refreshRules()
    }

    private fun refreshSwitches() {
        refreshingSwitches = true
        try {
            binding.autoSkipSwitch.isChecked = AutoSkipSettings.isEnabled(this)
            binding.shizukuSwitch.isChecked = AutoSkipSettings.useShizukuInput(this)
            binding.rootSwitch.isChecked = AutoSkipSettings.useRootInput(this)
            binding.serviceKeepAliveSwitch.isChecked = AutoSkipSettings.serviceKeepAliveEnabled(this)
            binding.daemonKeepAliveSwitch.isChecked = AutoSkipSettings.daemonKeepAliveEnabled(this)
        } finally {
            refreshingSwitches = false
        }
    }

    private fun setupSwitches() {
        refreshSwitches()
        val appModes = AutoSkipAppMode.entries
        binding.appModeInput.setAdapter(
            ArrayAdapter(
                this,
                android.R.layout.simple_dropdown_item_1line,
                appModes.map(::appModeLabel)
            )
        )
        refreshAppModeSelection()
        binding.appModeInput.setOnItemClickListener { _, _, position, _ ->
            if (!AccessUi.require(this)) {
                refreshAppModeSelection()
                return@setOnItemClickListener
            }
            val mode = appModes[position]
            if (mode != AutoSkipSettings.appMode(this)) {
                AutoSkipSettings.setAppMode(this, mode)
            }
        }
        binding.accessibilityStatusChip.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.autoSkipSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (refreshingSwitches) return@setOnCheckedChangeListener
            if (isChecked && !AccessUi.require(this)) {
                refreshSwitches()
                return@setOnCheckedChangeListener
            }
            AutoSkipSettings.setEnabled(this, isChecked)
            if (isChecked) {
                requestNotificationPermissionIfNeeded()
                autoEnableAccessibilityServiceIfNeeded()
            }
            refreshRules()
        }
        binding.shizukuSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (refreshingSwitches) return@setOnCheckedChangeListener
            if (isChecked && !AccessUi.require(this)) {
                refreshSwitches()
                return@setOnCheckedChangeListener
            }
            if (isChecked) PrivilegedPermissionGrantor.requestShizukuPermissionIfNeeded()
            AutoSkipSettings.setUseShizukuInput(this, isChecked)
        }
        binding.rootSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (refreshingSwitches) return@setOnCheckedChangeListener
            if (isChecked && !AccessUi.require(this)) {
                refreshSwitches()
                return@setOnCheckedChangeListener
            }
            AutoSkipSettings.setUseRootInput(this, isChecked)
        }
        binding.serviceKeepAliveSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (refreshingSwitches || keepAliveSwitchUpdateInProgress) return@setOnCheckedChangeListener
            if (isChecked && !AccessUi.require(this)) {
                refreshSwitches()
                return@setOnCheckedChangeListener
            }
            if (isChecked && !AutoSkipSettings.isBatteryUsageUnrestricted(this)) {
                AutoSkipSettings.setServiceKeepAliveEnabled(this, false)
                refreshServiceKeepAliveSwitch()
                requestUnrestrictedBatteryUsage()
                return@setOnCheckedChangeListener
            }
            AutoSkipSettings.setServiceKeepAliveEnabled(this, isChecked)
            AutoSkipDaemonManager.writeConfig(this)
            AutoSkipAccessibilityService.refreshRunningNotification(this)
            refreshKeepAliveStatus()
        }
        binding.daemonKeepAliveSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (refreshingSwitches || keepAliveSwitchUpdateInProgress) return@setOnCheckedChangeListener
            if (isChecked && !AccessUi.require(this)) {
                refreshSwitches()
                return@setOnCheckedChangeListener
            }
            setDaemonKeepAliveEnabled(isChecked)
        }
        refreshKeepAliveStatus()
    }

    private fun refreshAppModeSelection() {
        binding.appModeInput.setText(appModeLabel(AutoSkipSettings.appMode(this)), false)
    }

    private fun appModeLabel(mode: AutoSkipAppMode): String {
        return getString(
            if (mode == AutoSkipAppMode.WHITELIST) {
                R.string.auto_skip_whitelist_mode
            } else {
                R.string.auto_skip_blacklist_mode
            }
        )
    }

    private fun refreshServiceKeepAliveSwitch() {
        keepAliveSwitchUpdateInProgress = true
        binding.serviceKeepAliveSwitch.isChecked = AutoSkipSettings.serviceKeepAliveEnabled(this)
        keepAliveSwitchUpdateInProgress = false
    }

    private fun requestUnrestrictedBatteryUsage() {
        serviceKeepAliveRequestPending = true
        val requestIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            "package:$packageName".toUri()
        )
        val settingsIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        runCatching {
            startActivity(requestIntent.takeIf { it.resolveActivity(packageManager) != null } ?: settingsIntent)
        }.onFailure {
            serviceKeepAliveRequestPending = false
        }
    }

    private fun setDaemonKeepAliveEnabled(enabled: Boolean) {
        binding.daemonKeepAliveSwitch.isEnabled = false
        disposables.add(
            Observable.fromCallable {
                AutoSkipSettings.setDaemonKeepAliveEnabled(this, enabled)
                val result = if (enabled) {
                    AutoSkipDaemonManager.installOrUpdate(this)
                } else {
                    AutoSkipDaemonManager.stopAndUninstall(this)
                }
                if (enabled && !result.success) {
                    AutoSkipSettings.setDaemonKeepAliveEnabled(this, false)
                    AutoSkipDaemonManager.writeConfig(this)
                }
                result
            }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ result ->
                    AutoSkipAccessibilityService.refreshRunningNotification(this)
                    binding.daemonKeepAliveSwitch.isEnabled = true
                    keepAliveSwitchUpdateInProgress = true
                    binding.daemonKeepAliveSwitch.isChecked = AutoSkipSettings.daemonKeepAliveEnabled(this)
                    keepAliveSwitchUpdateInProgress = false
                    Toast.makeText(
                        this,
                        getString(
                            if (result.success) R.string.auto_skip_daemon_operation_success else R.string.auto_skip_daemon_operation_failed,
                            result.message
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                    refreshKeepAliveStatus()
                    binding.keepAliveStatusText.postDelayed({ refreshKeepAliveStatus() }, 1_500L)
                }, { error ->
                    AutoSkipSettings.setDaemonKeepAliveEnabled(this, false)
                    AutoSkipDaemonManager.writeConfig(this)
                    AutoSkipAccessibilityService.refreshRunningNotification(this)
                    binding.daemonKeepAliveSwitch.isEnabled = true
                    keepAliveSwitchUpdateInProgress = true
                    binding.daemonKeepAliveSwitch.isChecked = false
                    keepAliveSwitchUpdateInProgress = false
                    Toast.makeText(this, error.message ?: getString(R.string.auto_skip_daemon_operation_failed, "unknown"), Toast.LENGTH_LONG).show()
                    refreshKeepAliveStatus()
                })
        )
    }

    private fun repairDaemonIfStatusMissing() {
        if (!DeviceAccess.allowed || daemonRepairInProgress) return
        val now = System.currentTimeMillis()
        val status = AutoSkipDaemonManager.readStatus(this)
        val shouldRepair = shouldAutoRepairDaemon(
            daemonEnabled = AutoSkipSettings.daemonKeepAliveEnabled(this),
            statusLastCheckAt = status?.lastCheckAt,
            lastRepairAttemptAt = AutoSkipSettings.daemonLastRepairAttemptAt(this),
            now = now,
            statusSchemaVersion = status?.schemaVersion
        )
        if (!shouldRepair) return
        AutoSkipSettings.setDaemonLastRepairAttemptAt(this, now)
        daemonRepairInProgress = true
        disposables.add(
            Observable.fromCallable { AutoSkipDaemonManager.installOrUpdate(this) }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ result ->
                    daemonRepairInProgress = false
                    if (!result.success) {
                        Toast.makeText(
                            this,
                            getString(R.string.auto_skip_daemon_operation_failed, result.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    refreshKeepAliveStatus()
                    binding.keepAliveStatusText.postDelayed({ refreshKeepAliveStatus() }, 1_500L)
                }, { error ->
                    daemonRepairInProgress = false
                    Toast.makeText(this, error.message ?: getString(R.string.auto_skip_daemon_operation_failed, "unknown"), Toast.LENGTH_LONG).show()
                    refreshKeepAliveStatus()
                })
        )
    }

    private fun refreshKeepAliveStatus() {
        if (!DeviceAccess.allowed) {
            binding.keepAliveStatusText.setText(AuthorR.string.access_inactive)
            return
        }
        val health = AutoSkipHealth.read(this)
        val heartbeat = health?.lastHeartbeatAt?.takeIf { it > 0L }?.let { time ->
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))
        } ?: getString(R.string.auto_skip_never_updated)
        val lastError = health?.lastError?.takeIf { it.isNotBlank() } ?: "-"
        val serviceState = if (AutoSkipSettings.serviceKeepAliveEnabled(this)) {
            getString(R.string.auto_skip_source_state_on)
        } else {
            getString(R.string.auto_skip_source_state_off)
        }
        val daemonEnabled = AutoSkipSettings.daemonKeepAliveEnabled(this)
        val daemonState = if (daemonEnabled) {
            getString(R.string.auto_skip_source_state_on)
        } else {
            getString(R.string.auto_skip_source_state_off)
        }
        val keepAliveStatus = if (daemonEnabled) {
            val daemonStatus = AutoSkipDaemonManager.readStatus(this)?.let { status ->
                val lastCheck = status.lastCheckAt.takeIf { it > 0L }?.let { time ->
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))
                } ?: getString(R.string.auto_skip_never_updated)
                getString(
                    R.string.auto_skip_daemon_runtime_status,
                    status.processName.ifBlank { "fkad-daemon" },
                    status.pid,
                    if (status.connected) getString(R.string.auto_skip_source_state_on) else getString(R.string.auto_skip_source_state_off),
                    if (status.heartbeatAgeSeconds >= 0L) "${status.heartbeatAgeSeconds}s" else "-",
                    status.recoverCount,
                    lastCheck,
                    status.lastAction.ifBlank { "-" }
                )
            } ?: getString(R.string.auto_skip_never_updated)
            getString(
                R.string.auto_skip_keep_alive_status,
                serviceState,
                daemonState,
                heartbeat,
                lastError,
                daemonStatus
            )
        } else {
            getString(
                R.string.auto_skip_keep_alive_status_no_daemon_status,
                serviceState,
                daemonState,
                heartbeat,
                lastError
            )
        }
        binding.keepAliveStatusText.text = keepAliveStatus
    }

    private fun setupFilters() {
        binding.filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            filter = when (checkedIds.firstOrNull()) {
                R.id.filter_builtin -> RuleFilter.BUILTIN
                R.id.filter_subscription -> RuleFilter.SUBSCRIPTION
                R.id.filter_local -> RuleFilter.LOCAL
                R.id.filter_disabled -> RuleFilter.DISABLED
                else -> RuleFilter.ALL
            }
            filterRules()
        }
    }

    private fun refreshRules() {
        val requestId = ++refreshRulesRequestId
        filterRulesRequestId++
        reloadRulesDisposable?.let { disposables.remove(it) }
        filterRulesDisposable?.let { disposables.remove(it) }
        filterRulesDisposable = null
        val disposable = Observable.fromCallable {
            repository.viewState()
        }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ state ->
                if (requestId != refreshRulesRequestId) return@subscribe
                allRules = state.rules
                displayedSources = state.sources
                ruleStats = state.stats
                updateAccessibilityStatusAndStats(state.stats)
                filterRules()
            }, { error ->
                if (requestId != refreshRulesRequestId) return@subscribe
                Toast.makeText(this, error.message ?: getString(R.string.data_load_failed, ""), Toast.LENGTH_LONG).show()
            })
        reloadRulesDisposable = disposable
        disposables.add(disposable)
    }

    private fun filterRules() {
        if (ruleStats == null) return
        val requestId = ++filterRulesRequestId
        val currentRules = allRules
        val currentFilter = filter
        val currentQuery = searchQuery
        filterRulesDisposable?.let { disposables.remove(it) }
        val disposable = Observable.fromCallable {
            currentFilter.applyTo(currentRules, currentQuery)
        }
            .subscribeOn(Schedulers.computation())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ visibleRules ->
                if (requestId != filterRulesRequestId) return@subscribe
                adapter.updateData(visibleRules)
            }, { error ->
                if (requestId != filterRulesRequestId) return@subscribe
                Toast.makeText(this, error.message ?: getString(R.string.data_load_failed, ""), Toast.LENGTH_LONG).show()
            })
        filterRulesDisposable = disposable
        disposables.add(disposable)
    }

    private fun updateAccessibilityStatusAndStats(stats: AutoSkipRuleStats) {
        val accessibilityConfigured = isAccessibilityServiceConfigured()
        val accessibilityRunning = isAccessibilityServiceRunning()
        val accessibilityStateText = when {
            !DeviceAccess.allowed -> getString(AuthorR.string.access_read_only)
            accessibilityRunning -> getString(R.string.is_active)
            accessibilityConfigured -> getString(R.string.auto_skip_accessibility_status_reconnecting)
            else -> getString(R.string.not_active)
        }
        updateAccessibilityStatus(accessibilityRunning, accessibilityConfigured)
        updateStatsText(stats, accessibilityStateText)
    }

    private fun updateStatsText(stats: AutoSkipRuleStats, accessibilityStateText: String) {
        val lastUpdate = if (stats.lastUpdateTime > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(stats.lastUpdateTime))
        } else {
            getString(R.string.auto_skip_never_updated)
        }
        binding.statsText.text = getString(
            R.string.auto_skip_stats,
            stats.total,
            stats.enabled,
            stats.builtin,
            stats.subscription,
            stats.local,
            stats.sourceCount,
            lastUpdate,
            accessibilityStateText
        )
    }

    private fun isAccessibilityServiceConfigured(): Boolean {
        return PrivilegedPermissionGrantor.isAccessibilityServiceEnabled(this, expectedAccessibilityServiceName())
    }

    private fun isAccessibilityServiceRunning(): Boolean {
        // This activity shares the :autoskip process with the service, so this avoids stale Secure Settings state.
        return AutoSkipAccessibilityService.isConnectedInCurrentProcess()
    }

    private fun updateAccessibilityStatus(running: Boolean, configured: Boolean) {
        val textRes = when {
            !DeviceAccess.allowed -> AuthorR.string.access_read_only
            running -> R.string.auto_skip_accessibility_status_on
            configured -> R.string.auto_skip_accessibility_status_reconnecting
            else -> R.string.auto_skip_accessibility_status_off
        }
        binding.accessibilityStatusChip.setText(textRes)
        binding.accessibilityStatusChip.setChipIconResource(if (running) R.drawable.ic_success else R.drawable.ic_warn)
    }

    private fun requestNotificationPermissionIfNeeded(): Boolean {
        if (!DeviceAccess.allowed) return false
        if (canPostNotifications()) return true
        if (!notificationPermissionRequestInProgress) {
            notificationPermissionRequestInProgress = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_POST_NOTIFICATIONS)
        }
        return false
    }

    private fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun autoEnableAccessibilityServiceIfNeeded() {
        if (!DeviceAccess.allowed) return
        if (isAccessibilityServiceRunning() || autoEnableAccessibilityInProgress) return
        autoEnableAccessibilityInProgress = true
        if (PrivilegedPermissionGrantor.requestShizukuPermissionIfNeeded()) {
            Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_waiting, Toast.LENGTH_LONG).show()
            return
        }
        runAutoEnableAccessibilityService()
    }

    private fun runAutoEnableAccessibilityService() {
        if (!DeviceAccess.allowed) {
            autoEnableAccessibilityInProgress = false
            return
        }
        disposables.add(
            Observable.fromCallable {
                PrivilegedPermissionGrantor.ensureAccessibilityServiceEnabled(this, AutoSkipAccessibilityService::class.java)
            }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ result ->
                    autoEnableAccessibilityInProgress = false
                    when (result) {
                        PrivilegedPermissionGrantor.GrantResult.GRANTED -> {
                            Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_success, Toast.LENGTH_SHORT).show()
                            scheduleAccessibilityStatusRefresh()
                        }
                        PrivilegedPermissionGrantor.GrantResult.WAITING_FOR_SHIZUKU -> {
                            Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_waiting, Toast.LENGTH_LONG).show()
                        }
                        PrivilegedPermissionGrantor.GrantResult.WAITING_FOR_SETTINGS_LOCK -> {
                            Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_settings_busy, Toast.LENGTH_LONG).show()
                            scheduleAccessibilityStatusRefresh()
                        }
                        PrivilegedPermissionGrantor.GrantResult.FAILED -> {
                            Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                    refreshRules()
                }, {
                    autoEnableAccessibilityInProgress = false
                    Toast.makeText(this, R.string.auto_skip_auto_enable_accessibility_failed, Toast.LENGTH_LONG).show()
                    refreshRules()
                })
        )
    }

    private fun scheduleAccessibilityStatusRefresh() {
        disposables.add(
            Observable.timer(800L, TimeUnit.MILLISECONDS)
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe {
                    if (isAccessibilityServiceRunning() && canPostNotifications()) {
                        AutoSkipAccessibilityService.refreshRunningNotification(this)
                    }
                    refreshRules()
                }
        )
    }

    private fun expectedAccessibilityServiceName(): String {
        return ComponentName(this, AutoSkipAccessibilityService::class.java).flattenToString()
    }

    private fun updateRules() {
        previewSubscription { repository.prepare() }
    }

    private fun previewSubscription(prepare: () -> AutoSkipRuleRepository.PreparedUpdate) {
        if (!AccessUi.require(this)) return
        disposables.add(Observable.fromCallable { prepare() }.subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread()).subscribe({ update ->
                refreshRules()
                if (!update.result.success) {
                    showUpdateResult(update.result)
                } else {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(update.result.message)
                        .setMessage(com.hujiayucc.hook.autoskip.describeUpdate(this, update))
                        .setNegativeButton(android.R.string.cancel,null)
                        .setPositiveButton(android.R.string.ok) { _, _ -> runUpdateOperation(update.applyUpdate) }
                        .show()
                }
            }, { error ->
                Toast.makeText(this,error.message ?: getString(R.string.auto_skip_update_failed),Toast.LENGTH_LONG).show()
            }))
    }

    private fun runUpdateOperation(operation: () -> AutoSkipUpdateResult) {
        if (!AccessUi.require(this)) return
        disposables.add(
            Observable.fromCallable { operation() }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ result ->
                    showUpdateResult(result)
                    refreshRules()
                }, { error ->
                    Toast.makeText(this, error.message ?: getString(R.string.auto_skip_update_failed), Toast.LENGTH_LONG).show()
                    refreshRules()
                })
        )
    }

    private fun runBackgroundTask(task: () -> Unit) {
        disposables.add(
            Observable.fromCallable {
                task()
                true
            }
                .subscribeOn(Schedulers.single())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({
                    refreshRules()
                }, { error ->
                    Toast.makeText(this, error.message ?: getString(R.string.auto_skip_update_failed), Toast.LENGTH_LONG).show()
                    refreshRules()
                })
        )
    }

    private fun showAddSourceDialog(fromImport: Boolean = false) {
        if (!AccessUi.require(this)) return
        val editor = DialogAutoSkipRuleImportBinding.inflate(layoutInflater)
        editor.importInputLayout.hint = getString(R.string.auto_skip_subscription_url_hint)
        editor.importInput.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(if (fromImport) R.string.auto_skip_import_url else R.string.auto_skip_add_subscription)
                .setView(editor.root)
                .setPositiveButton(R.string.auto_skip_import_preview) { _, _ ->
                    addSourceAndUpdate(editor.importInput.text?.toString().orEmpty())
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun showManageSourcesDialog() {
        val sources = displayedSources
        if (sources.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_skip_manage_subscriptions)
                .setMessage(R.string.auto_skip_no_subscriptions)
                .setPositiveButton(R.string.close, null)
                .show()
            return
        }
        val items = sources.map { source ->
            val state = getString(if (source.enabled) R.string.auto_skip_source_state_on else R.string.auto_skip_source_state_off)
            "$state ${compactUrl(source.url)}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_skip_manage_subscriptions)
            .setItems(items) { _, which -> showSourceActions(sources[which]) }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun showSourceActions(source: AutoSkipRuleSourceConfig) {
        val message = buildString {
            append(source.url)
            append("\n\n").append(getString(R.string.auto_skip_source_id_label)).append(": ").append(source.id)
            append("\n").append(getString(R.string.auto_skip_source_enabled_label)).append(": ")
                .append(getString(if (source.enabled) R.string.auto_skip_source_state_enabled else R.string.auto_skip_source_state_disabled))
            append("\n").append(getString(R.string.auto_skip_source_updated_label)).append(": ").append(formatTime(source.lastUpdateTime))
            append("\n").append(getString(R.string.auto_skip_source_result_label)).append(": ").append(source.lastResult.ifBlank { "-" })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_skip_source_detail)
            .setMessage(message)
            .setPositiveButton(AccessUi.lockedLabel(this, if (source.enabled) R.string.auto_skip_disable_source
                else R.string.auto_skip_enable_source)) { _, _ ->
                runUpdateOperation { repository.setSourceEnabled(source.id, !source.enabled) }
            }
            .setNegativeButton(AccessUi.lockedLabel(this, R.string.auto_skip_delete_source)) { _, _ -> confirmDeleteSource(source) }
            .setNeutralButton(R.string.close, null)
            .show()
    }

    private fun confirmDeleteSource(source: AutoSkipRuleSourceConfig) {
        if (!AccessUi.require(this)) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_skip_delete_source)
            .setMessage(getString(R.string.auto_skip_delete_subscription_confirm, source.url))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                runUpdateOperation { repository.deleteSource(source.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showRuleImportOptions() {
        val options = listOf<Pair<Int, () -> Unit>>(
            R.string.auto_skip_import_file to ::pickLocalRuleFile,
            R.string.auto_skip_import_text to ::showLocalRuleTextImport,
            R.string.auto_skip_import_url to { showAddSourceDialog(fromImport = true) },
            R.string.auto_skip_visual_rule_editor to { showLocalRuleEditor(null) }
        )
        showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_skip_import_rules)
                .setItems(options.map { getString(it.first) }.toTypedArray()) { _, which ->
                    options[which].second()
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun pickLocalRuleFile() {
        if (!AccessUi.require(this)) return
        try {
            // Some document providers have no registered MIME type for .json5 files.
            ruleFilePicker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            showLocalImportError(getString(R.string.auto_skip_file_picker_unavailable))
        }
    }

    private fun previewLocalRuleFile(uri: Uri) {
        if (!AccessUi.require(this) || isFinishing) return
        val pending = SerialDisposable()
        disposables.add(pending)
        val loading = showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_skip_import_file)
                .setMessage(R.string.loading)
                .setNegativeButton(R.string.cancel, null)
        ) { disposables.remove(pending) }
        prepareLocalImport(
            loading,
            pending,
            prepare = { repository.prepareLocalImport(uri, it) },
            onPrepared = { update ->
                loading.dismiss()
                showLocalImportConfirmation(update)
            },
            onError = { message ->
                loading.dismiss()
                showLocalImportError(message)
            }
        )
    }

    private fun showLocalRuleTextImport() {
        if (!AccessUi.require(this)) return
        val editor = DialogAutoSkipRuleImportBinding.inflate(layoutInflater)
        val pending = SerialDisposable()
        disposables.add(pending)
        val dialog = showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_skip_import_text)
                .setView(editor.root)
                .setPositiveButton(R.string.auto_skip_import_preview, null)
                .setNegativeButton(R.string.cancel, null)
        ) { disposables.remove(pending) }
        val preview = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        val input = editor.importInput
        fun enableInput() {
            if (!dialog.isShowing) return
            preview.setText(R.string.auto_skip_import_preview)
            preview.isEnabled = true
            input.isEnabled = true
        }
        preview.setOnClickListener {
            if (!AccessUi.require(this)) return@setOnClickListener
            editor.importInputLayout.error = null
            val json = input.text?.toString().orEmpty()
            preview.isEnabled = false
            preview.setText(R.string.loading)
            input.isEnabled = false
            prepareLocalImport(
                dialog,
                pending,
                prepare = { repository.prepareLocalImport(json, it) },
                onPrepared = { update ->
                    showLocalImportConfirmation(update, onApply = { dialog.dismiss() }, onDismiss = ::enableInput)
                },
                onError = { message ->
                    editor.importInputLayout.error = message
                    enableInput()
                }
            )
        }
    }

    private fun prepareLocalImport(
        dialog: AlertDialog,
        pending: SerialDisposable,
        prepare: (CancellationSignal) -> AutoSkipRuleRepository.PreparedUpdate,
        onPrepared: (AutoSkipRuleRepository.PreparedUpdate) -> Unit,
        onError: (String) -> Unit
    ) {
        pending.set(
            Single.create<AutoSkipRuleRepository.PreparedUpdate> { emitter ->
                val cancellation = CancellationSignal()
                emitter.setCancellable { cancellation.cancel() }
                if (emitter.isDisposed) return@create
                try {
                    emitter.onSuccess(prepare(cancellation))
                } catch (error: Exception) {
                    emitter.tryOnError(error)
                }
            }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ update ->
                    if (dialog.isShowing && !isFinishing) {
                        if (update.result.success) onPrepared(update) else onError(update.result.message)
                    }
                }, { error ->
                    if (dialog.isShowing && !isFinishing) {
                        onError(error.message ?: getString(R.string.auto_skip_import_failed))
                    }
                })
        )
    }

    private fun showLocalImportConfirmation(
        update: AutoSkipRuleRepository.PreparedUpdate,
        onApply: () -> Unit = {},
        onDismiss: () -> Unit = {}
    ) {
        val result = update.result
        val message = buildString {
            append(result.details.take(MAX_DIALOG_CHARS))
            if (update.overlaps.isNotEmpty()) {
                append("\n\n").appendLine(getString(R.string.skip_extra_subscription_overlap))
                append(update.overlaps.joinToString("\n").take(MAX_DIALOG_CHARS))
            }
        }
        val dialog = showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(result.message)
                .setMessage(message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.auto_skip_import_confirm, null),
            onDismiss
        )
        val confirm = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        confirm.setOnClickListener {
            if (!AccessUi.require(this)) return@setOnClickListener
            confirm.isEnabled = false
            dialog.dismiss()
            onApply()
            runUpdateOperation(update.applyUpdate)
        }
    }

    private fun showLocalImportError(message: String) {
        showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_skip_import_failed)
                .setMessage(message)
                .setPositiveButton(R.string.close, null)
        )
    }

    private fun showImportDialog(builder: MaterialAlertDialogBuilder, onDismiss: () -> Unit = {}): AlertDialog {
        val dialog = builder.create()
        importDialogs.add(dialog)
        dialog.setOnDismissListener {
            importDialogs.remove(dialog)
            onDismiss()
        }
        dialog.show()
        return dialog
    }

    private fun addSourceAndUpdate(url: String) {
        previewSubscription { repository.prepareNew(url) }
    }

    private fun showLocalRuleEditor(rule: AutoSkipRule?) {
        if (!AccessUi.require(this)) return
        val editor = DialogAutoSkipRuleEditorBinding.inflate(LayoutInflater.from(this))
        setupRuleEditor(editor, rule)
        MaterialAlertDialogBuilder(this)
            .setTitle(if (rule == null) R.string.auto_skip_add_local_rule else R.string.auto_skip_edit_rule)
            .setView(editor.root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val localRuleJson = buildLocalRuleJson(editor, rule)
                runUpdateOperation {
                    runCatching { repository.saveLocalRule(localRuleJson, rule?.id) }
                        .getOrElse { error -> AutoSkipUpdateResult(false, error.message ?: getString(R.string.auto_skip_save_failed), 0, 0, 1) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.auto_skip_advanced_json) { _, _ -> showLocalRuleJsonEditor(rule) }
            .show()
    }

    private fun showLocalRuleJsonEditor(rule: AutoSkipRule?) {
        if (!AccessUi.require(this)) return
        val editor = DialogAutoSkipRuleImportBinding.inflate(layoutInflater)
        val input = editor.importInput.apply {
            setText(rule?.toJson()?.toString(2) ?: defaultLocalRuleJson())
            setSelection(length())
        }
        showImportDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_skip_advanced_json)
                .setView(editor.root)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val localRuleJson = input.text?.toString().orEmpty()
                    runUpdateOperation {
                        runCatching { repository.saveLocalRule(localRuleJson, rule?.id) }
                            .getOrElse { error -> AutoSkipUpdateResult(false, error.message ?: getString(R.string.auto_skip_save_failed), 0, 0, 1) }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun confirmDeleteLocalRule(rule: AutoSkipRule) {
        if (!AccessUi.require(this)) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_skip_delete_rule)
            .setMessage(getString(R.string.auto_skip_delete_rule_confirm, rule.name))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                runUpdateOperation { repository.deleteLocalRule(rule.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showExportRulesDialog() {
        disposables.add(
            Observable.fromCallable {
                repository.rules().joinToString(prefix = "[", postfix = "]") { it.toJson().toString() }
            }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ body ->
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.auto_skip_export_rules)
                        .setMessage(body.take(MAX_DIALOG_CHARS))
                        .setPositiveButton(R.string.close, null)
                        .setNeutralButton(R.string.auto_skip_copy_json) { _, _ -> copyToClipboard(body) }
                        .show()
                }, { error ->
                    Toast.makeText(this, error.message ?: getString(R.string.data_load_failed, ""), Toast.LENGTH_LONG).show()
                })
        )
    }

    private fun confirmClearCache() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_skip_clear_cache)
            .setMessage(R.string.auto_skip_clear_cache_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                runBackgroundTask { repository.clearSubscriptionCache() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showRuleDetail(rule: AutoSkipRule) {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(rule.name)
            .setMessage(rule.toJson().toString(2))
            .setPositiveButton(R.string.close, null)
        if (rule.source == AutoSkipRuleSource.LOCAL) {
            builder.setNegativeButton(AccessUi.lockedLabel(this, R.string.auto_skip_edit_rule)) { _, _ -> showLocalRuleEditor(rule) }
            builder.setNeutralButton(AccessUi.lockedLabel(this, R.string.auto_skip_delete_rule)) { _, _ -> confirmDeleteLocalRule(rule) }
        } else {
            builder.setNeutralButton(R.string.auto_skip_copy_json) { _, _ -> copyToClipboard(rule.toJson().toString(2)) }
        }
        builder.show()
    }

    private fun showUpdateResult(result: AutoSkipUpdateResult) {
        val body = buildString {
            append(result.message)
            append("\n\n").append(getString(R.string.auto_skip_result_added_label)).append(": ").append(result.added)
            append("\n").append(getString(R.string.auto_skip_result_changed_label)).append(": ").append(result.changed)
            append("\n").append(getString(R.string.auto_skip_result_removed_label)).append(": ").append(result.removed)
            append("\n").append(getString(R.string.auto_skip_result_failed_label)).append(": ").append(result.failed)
            if (result.details.isNotBlank()) {
                append("\n\n").append(result.details)
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_skip_update_result)
            .setMessage(body.take(MAX_DIALOG_CHARS))
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.auto_skip_rules), text))
        Toast.makeText(this, R.string.auto_skip_copied, Toast.LENGTH_SHORT).show()
    }

    private fun formatTime(time: Long): String {
        if (time <= 0L) return getString(R.string.auto_skip_never_updated)
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(time))
    }

    private fun compactUrl(url: String): String {
        return url.removePrefix("https://").removePrefix("http://").take(80)
    }

    companion object {
        private const val MAX_DIALOG_CHARS = 12000
        private const val REQUEST_POST_NOTIFICATIONS = 2602
    }
}
