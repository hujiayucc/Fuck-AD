package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.observeAccess

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.activity.BaseActivity
import com.hujiayucc.hook.ui.activity.MainActivity
import com.hujiayucc.hook.ui.dashboard.DashboardHttpException
import com.hujiayucc.hook.ui.dashboard.action
import com.hujiayucc.hook.ui.dashboard.dashboardColumn
import com.hujiayucc.hook.ui.dashboard.dp
import com.hujiayucc.hook.ui.dashboard.text
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class ControlCenterActivity : BaseActivity<View>() {
    internal val backupFiles = BackupFiles(this)
    private lateinit var body: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private var generation = 0
    private var logQuery = ""
    private var logResult = 0
    private var logPeriod = 0
    private var logPackage: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logQuery = savedInstanceState?.getString("query").orEmpty()
        logPackage = savedInstanceState?.getString("logPackage")
        logResult = savedInstanceState?.getInt("logResult") ?: 0
        logPeriod = savedInstanceState?.getInt("logPeriod") ?: 0
        val root = dashboardColumn().apply {
            fitsSystemWindows = true
            setBackgroundColor(com.google.android.material.color.MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorSurface, 0xFFFDF8FF.toInt()
            ))
        }
        toolbar = MaterialToolbar(this)
        root.addView(toolbar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        body = dashboardColumn().apply { setPadding(dp(16), dp(8), dp(16), dp(16)) }
        val content = if (intent.getStringExtra("page") == "logs") body else ScrollView(this).apply {
            isFillViewport = true
            addView(body)
        }
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        observeAccess { refresh() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("query", logQuery)
        outState.putString("logPackage", logPackage)
        outState.putInt("logResult", logResult)
        outState.putInt("logPeriod", logPeriod)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    internal fun label(message: String) { body.text(message) }

    internal fun action(title: String, click: () -> Unit) { body.action(title, click) }

    internal fun lockedAction(title: String, cloud: Boolean = false, click: () -> Unit) {
        val label = if (AccessUi.permitted(cloud)) title else getString(AuthorR.string.access_locked_format, title)
        body.action(label) { if (AccessUi.require(this, cloud)) click() }
    }

    internal fun toggle(
        title: String, checked: Boolean, restricted: Boolean = true, mayDisable: Boolean = false,
        change: (Boolean) -> Unit
    ) {
        body.addView(MaterialSwitch(this).apply {
            text = title
            isChecked = checked
            minHeight = dp(48)
            AccessUi.mark(this, restricted && !DeviceAccess.allowed)
            setOnCheckedChangeListener { _, enabled ->
                if (!restricted || (mayDisable && !enabled) || AccessUi.require(context)) change(enabled)
                else isChecked = checked
            }
        })
    }

    internal fun confirm(message: String, yes: () -> Unit) {
        MaterialAlertDialogBuilder(this).setMessage(message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> yes() }.show()
    }

    internal fun <T> work(block: () -> T, done: (T) -> Unit) {
        if (isDestroyed || isFinishing) return
        val started = generation
        try {
            executor.execute {
                val result = runCatching(block)
                handler.post {
                    if (isDestroyed || isFinishing || started != generation) return@post
                    result.onSuccess(done).onFailure { error ->
                        val message = if (error is DashboardHttpException) when (error.status) {
                            401 -> AuthorR.string.dashboard_login_required
                            404, 405, 501, 503 -> R.string.dashboard_service_unavailable
                            403 -> AuthorR.string.dashboard_sync_forbidden
                            else -> R.string.dashboard_failure
                        } else R.string.dashboard_failure
                        notify(message)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            if (!isDestroyed && !isFinishing) notify(R.string.dashboard_failure)
        }
    }

    internal fun refresh() {
        generation++
        body.removeAllViews()
        (body.parent as? ScrollView)?.scrollTo(0, 0)
        when (intent.getStringExtra("page")) {
            "logs" -> page(R.string.auto_skip_hit_logs, ::renderLogs)
            "app" -> page(R.string.dashboard_app_config, ::renderApp)
            "privacy" -> page(R.string.dashboard_privacy, ::renderPrivacy)
            "backup" -> page(R.string.dashboard_backup) { renderBackup() }
            "subscriptions" -> page(R.string.dashboard_subscriptions) { renderSubscriptions() }
            else -> finish()
        }
    }

    private fun page(@StringRes title: Int, render: () -> Unit) {
        supportActionBar?.setTitle(title)
        render()
    }

    private fun notify(@StringRes message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun action(@StringRes title: Int, click: () -> Unit) = action(getString(title), click)

    private fun renderLogs() {
        val search = TextInputLayout(this).apply {
            hint = getString(R.string.dashboard_log_search)
        }
        val field = TextInputEditText(search.context).apply {
            isSingleLine = true
            setText(logQuery)
        }
        search.addView(field)
        body.addView(search)
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(controls)
        val resultButton = filterButton(R.string.dashboard_log_result, controls)
        val periodButton = filterButton(R.string.dashboard_log_time, controls)
        val appsButton = filterButton(R.string.dashboard_apps, controls)
        action(R.string.auto_skip_clear_logs) {
            confirm(getString(R.string.dashboard_clear_log_confirm)) {
                work(block = { AutoSkipHitLogStore.clearHitLogs(applicationContext) }) { refresh() }
            }
        }
        val list = ListView(this).apply {
            divider = null
            isNestedScrollingEnabled = true
        }
        body.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val empty = body.text(getString(R.string.dashboard_loading))
        work(block = {
            val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            val rows = AutoSkipHitLogStore.hitLogs(applicationContext)
            val apps = rows.map(AutoSkipHitLog::packageName).distinct().associateWith { pkg ->
                runCatching {
                    @Suppress("DEPRECATION")
                    val info = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(info).toString()
                }.getOrDefault(pkg)
            }
            val entries = rows.map { item ->
                val app = apps.getValue(item.packageName)
                val timestamp = formatter.format(Date(item.time))
                val details = app + " · " + timestamp + " · " + status(item)
                LogEntry(item, item.ruleName + "\n" + details, app)
            }
            entries to apps
        }) { (rows, apps) ->
            val packages = apps.keys.sortedBy(apps::getValue)
            var visible = emptyList<LogEntry>()
            val results = intArrayOf(
                R.string.dashboard_log_all, R.string.dashboard_result_verified, R.string.dashboard_result_changed,
                R.string.dashboard_result_failed, R.string.dashboard_result_unconfirmed
            )
            val periods = intArrayOf(
                R.string.dashboard_log_all, R.string.dashboard_log_day,
                R.string.dashboard_log_week, R.string.dashboard_log_month
            )
            val kinds = listOf("", "confirmed", "changed", "failed", "unverified")
            fun update() {
                resultButton.setText(if (logResult == 0) R.string.dashboard_log_result else results[logResult])
                periodButton.setText(if (logPeriod == 0) R.string.dashboard_log_time else periods[logPeriod])
                appsButton.text = apps[logPackage] ?: getString(R.string.dashboard_apps)
                val days = listOf(0, 1, 7, 30)[logPeriod]
                val since = if (days == 0) Long.MIN_VALUE else System.currentTimeMillis() - days * 86_400_000L
                visible = rows.filter { row ->
                    val item = row.item
                    (logPackage == null || item.packageName == logPackage) &&
                        (logResult == 0 || verificationKind(item.result) == kinds[logResult]) &&
                        item.time >= since &&
                        (logQuery.isBlank() || item.ruleName.contains(logQuery, true) ||
                            item.packageName.contains(logQuery, true) || item.ruleId.contains(logQuery, true) ||
                            row.app.contains(logQuery, true))
                }
                list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, visible.map(LogEntry::line))
                list.isVisible = visible.isNotEmpty()
                empty.setText(R.string.dashboard_empty)
                empty.isVisible = visible.isEmpty()
            }
            field.doAfterTextChanged {
                logQuery = it?.toString()?.trim().orEmpty()
                update()
            }
            resultButton.setOnClickListener {
                choices(R.string.dashboard_log_result, results.map(::getString), logResult) { logResult = it; update() }
            }
            periodButton.setOnClickListener {
                choices(R.string.dashboard_log_time, periods.map(::getString), logPeriod) { logPeriod = it; update() }
            }
            appsButton.setOnClickListener {
                choices(R.string.dashboard_apps, listOf(getString(R.string.dashboard_all)) + packages.map { pkg ->
                    apps.getValue(pkg).let { name -> if (name == pkg) pkg else name + "\n" + pkg }
                },
                    logPackage?.let(packages::indexOf)?.plus(1) ?: 0) {
                    logPackage = packages.getOrNull(it - 1)
                    update()
                }
            }
            list.setOnItemClickListener { _, _, position, _ -> visible.getOrNull(position)?.item?.let(::showEntry) }
            update()
        }
    }

    private data class LogEntry(val item: AutoSkipHitLog, val line: String, val app: String)

    private fun filterButton(@StringRes label: Int, controls: LinearLayout) =
        com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            setText(label)
            maxLines = 2
            controls.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            })
        }

    private fun status(entry: AutoSkipHitLog): String = getString(when (verificationKind(entry.result)) {
        "confirmed" -> R.string.dashboard_result_verified
        "changed" -> R.string.dashboard_result_changed
        "failed" -> R.string.dashboard_result_failed
        else -> R.string.dashboard_result_unconfirmed
    })

    private fun showEntry(entry: AutoSkipHitLog) {
        val result = buildString {
            appendLine(entry.packageName)
            if (entry.activity.isNotBlank()) appendLine(entry.activity)
            appendLine(format.format(Date(entry.time)))
            appendLine("${entry.ruleId} · ${status(entry)}")
            appendLine("${entry.executor} · (${entry.x}, ${entry.y})")
            append(entry.result)
        }
        val items = dashboardColumn().apply {
            setPadding(dp(20), 0, dp(20), dp(12))
            text(result)
            action(R.string.dashboard_feedback) {
                startActivity(Intent(this@ControlCenterActivity, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_OPEN_FEEDBACK)
                    .putExtra("packageName", entry.packageName)
                    .putExtra("ruleId", entry.ruleId))
            }
            action(AccessUi.lockedLabel(this@ControlCenterActivity, R.string.dashboard_disable_rule)) {
                if (!AccessUi.require(this@ControlCenterActivity)) return@action
                confirm(getString(R.string.dashboard_disable_rule_confirm)) {
                    work(block = {
                        AutoSkipSettings.setRuleEnabled(applicationContext, entry.ruleId, false)
                        SkipPolicy.changed()
                    }) { notify(R.string.dashboard_saved) }
                }
            }
            action(AccessUi.lockedLabel(this@ControlCenterActivity, R.string.dashboard_exclude_app_rule)) {
                if (!AccessUi.require(this@ControlCenterActivity)) return@action
                changeFeature {
                    val key = "except:${entry.packageName}"
                    putStringSet(key, featurePrefs().getStringSet(key, emptySet()).orEmpty() + entry.ruleId)
                }
            }
        }
        MaterialAlertDialogBuilder(this).setTitle(entry.ruleName).setView(
            ScrollView(this).apply { addView(items) }
        ).setPositiveButton(R.string.close, null).show()
    }

    private data class AppConfiguration(
        val packageName: String,
        val active: Boolean,
        val global: Boolean,
        val mode: AutoSkipAppMode,
        val onAllowlist: Boolean,
        val onBlocklist: Boolean,
        val protectionEnabled: Boolean,
        val forcedProtection: Boolean,
        val until: Long,
        val cooldown: Long,
        val sources: Map<AutoSkipRuleSource, Boolean>,
        val exceptions: Set<String>,
        val rules: List<AutoSkipRule>
    )

    private fun renderApp() {
        val pkg = intent.getStringExtra("pkg")?.takeIf(String::isNotBlank) ?: return
        label(pkg)
        work(block = {
            val app = applicationContext
            val prefs = app.featurePrefs()
            val repo = AutoSkipRuleRepository(app)
            val protectionEnabled = prefs.getBoolean("protected:$pkg", false)
            AppConfiguration(
                pkg, prefs.getBoolean("active:$pkg", true), AutoSkipSettings.isEnabled(app),
                AutoSkipSettings.appMode(app), pkg in AutoSkipSettings.appPackages(app, AutoSkipAppMode.WHITELIST),
                pkg in AutoSkipSettings.appPackages(app, AutoSkipAppMode.BLACKLIST), protectionEnabled,
                repo.isProtected(pkg, null) && !protectionEnabled,
                prefs.getLong("until:$pkg", 0L), prefs.getLong("cooldown:$pkg", 3000L),
                AutoSkipRuleSource.entries.associateWith { source -> prefs.getBoolean("source:$pkg:${source.name}", true) },
                prefs.getStringSet("except:$pkg", emptySet()).orEmpty().toSet(),
                repo.rules().filter { it.packageName == pkg || it.packageName == "*" }
            )
        }) { config ->
            toggle(getString(R.string.auto_skip_enable), config.global, mayDisable = true) { value ->
                work(block = {
                    AutoSkipSettings.setEnabled(applicationContext, value)
                    SkipPolicy.changed()
                }) { refresh() }
            }
            lockedAction(getString(R.string.dashboard_current_mode,
                getString(if (config.mode == AutoSkipAppMode.WHITELIST) R.string.auto_skip_whitelist_mode else R.string.auto_skip_blacklist_mode))) {
                val modes = AutoSkipAppMode.entries
                choices(R.string.auto_skip_app_mode, modes.map {
                    getString(if (it == AutoSkipAppMode.WHITELIST) R.string.auto_skip_whitelist_mode else R.string.auto_skip_blacklist_mode)
                }, modes.indexOf(config.mode)) { selected ->
                    work(block = {
                        AutoSkipSettings.setAppMode(applicationContext, modes[selected])
                        SkipPolicy.changed()
                    }) { refresh() }
                }
            }
            toggle(getString(R.string.dashboard_in_allowlist), config.onAllowlist) {
                editAppMode(pkg, AutoSkipAppMode.WHITELIST, it)
            }
            toggle(getString(R.string.dashboard_in_blocklist), config.onBlocklist) {
                editAppMode(pkg, AutoSkipAppMode.BLACKLIST, it)
            }
            toggle(getString(R.string.dashboard_app_enabled), config.active) { value ->
                changeFeature { putBoolean("active:$pkg", value) }
            }
            toggle(getString(R.string.dashboard_protect_app), config.protectionEnabled) { value ->
                changeFeature { putBoolean("protected:$pkg", value) }
            }
            if (config.forcedProtection) label(getString(R.string.dashboard_builtin_protection))
            if (config.until > System.currentTimeMillis()) label(getString(
                R.string.dashboard_paused_until, if (config.until == Long.MAX_VALUE) getString(R.string.dashboard_pause_manual)
                else format.format(Date(config.until))
            ))
            lockedAction(getString(R.string.dashboard_pause)) { pauseApp(pkg) }
            lockedAction(getString(R.string.dashboard_cooldown, config.cooldown)) { editCooldown(pkg, config.cooldown) }
            label(getString(R.string.dashboard_rule_sources))
            config.sources.forEach { (source, enabled) ->
                val text = when (source) {
                    AutoSkipRuleSource.BUILTIN -> R.string.auto_skip_filter_builtin
                    AutoSkipRuleSource.SUBSCRIPTION -> R.string.auto_skip_filter_subscription
                    AutoSkipRuleSource.LOCAL -> R.string.auto_skip_filter_local
                }
                toggle(getString(text), enabled) { value ->
                    changeFeature { putBoolean("source:$pkg:${source.name}", value) }
                }
            }
            lockedAction(getString(R.string.dashboard_exception_count, config.exceptions.size)) { editExceptions(config) }
        }
    }

    private fun editAppMode(pkg: String, mode: AutoSkipAppMode, listed: Boolean) {
        work(block = {
            AutoSkipSettings.setAppListed(applicationContext, mode, pkg, listed)
            SkipPolicy.changed()
        }) { refresh() }
    }

    private fun pauseApp(pkg: String) {
        val labels = intArrayOf(
            R.string.dashboard_resume, R.string.dashboard_pause_5, R.string.dashboard_pause_15,
            R.string.dashboard_pause_60, R.string.dashboard_pause_manual
        )
        choices(R.string.dashboard_pause, labels.map(::getString), -1) { index ->
            val value = when (index) {
                0 -> 0L
                4 -> Long.MAX_VALUE
                else -> System.currentTimeMillis() + listOf(0, 5, 15, 60)[index] * 60_000L
            }
            changeFeature { putLong("until:$pkg", value) }
        }
    }

    private fun editCooldown(pkg: String, current: Long) {
        val field = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(8))
            setText(current.toString())
            selectAll()
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.dashboard_cooldown_title)
            .setView(field).setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = field.text?.toString()?.toLongOrNull()
                if (value == null || value !in 500L..86_400_000L) {
                    field.error = getString(R.string.dashboard_cooldown_range)
                    return@setOnClickListener
                }
                dialog.dismiss()
                changeFeature { putLong("cooldown:$pkg", value) }
            }
        }
        dialog.show()
    }

    private fun editExceptions(config: AppConfiguration) {
        val names = config.rules.distinctBy(AutoSkipRule::id).associate { it.id to it.name }
        val entries = (names.keys + config.exceptions).toList()
        if (entries.isEmpty()) {
            notify(R.string.dashboard_empty)
            return
        }
        val selected = BooleanArray(entries.size) { entries[it] in config.exceptions }
        MaterialAlertDialogBuilder(this).setTitle(R.string.dashboard_exclude_app_rule)
            .setMultiChoiceItems(entries.map { names[it] ?: it }.toTypedArray(), selected) { _, index, enabled ->
                selected[index] = enabled
            }.setPositiveButton(android.R.string.ok) { _, _ ->
                changeFeature { putStringSet("except:${config.packageName}", entries.filterIndexed { index, _ -> selected[index] }.toSet()) }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun renderPrivacy() {
        work(block = {
            val prefs = featurePrefs()
            Triple(prefs.getBoolean("stats", true), prefs.getBoolean("logs", true), prefs.getInt("days", 7))
        }) { (statsEnabled, logsEnabled, days) ->
            toggle(getString(R.string.dashboard_local_stats), statsEnabled, restricted = false) {
                changeFeature(restricted = false) { putBoolean("stats", it) }
            }
            toggle(getString(R.string.dashboard_log_details), logsEnabled, restricted = false) {
                changeFeature(restricted = false) { putBoolean("logs", it) }
            }
            val values = listOf(1, 3, 7, 14, 30, 90)
            action(resources.getQuantityString(R.plurals.dashboard_retention, days, days)) {
                choices(
                    R.string.dashboard_retention_title, values.map { resources.getQuantityString(R.plurals.dashboard_days, it, it) },
                    values.indexOf(days)
                ) { index ->
                    work(block = {
                        check(featurePrefs().edit().putInt("days", values[index]).commit())
                        AutoSkipHitLogStore.purge(applicationContext)
                        SkipPolicy.changed()
                    }) { refresh() }
                }
            }
            action(R.string.auto_skip_clear_logs) {
                confirm(getString(R.string.dashboard_clear_log_confirm)) {
                    work(block = { AutoSkipHitLogStore.clearHitLogs(applicationContext) }) { notify(R.string.dashboard_saved) }
                }
            }
            action(R.string.dashboard_clear_stats) {
                confirm(getString(R.string.dashboard_clear_stats_confirm)) {
                    work(block = { AutoSkipHitLogStore.clear(applicationContext, all = true) }) { notify(R.string.dashboard_saved) }
                }
            }
        }
    }

    private fun choices(@StringRes title: Int, labels: List<String>, current: Int, change: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, index ->
                dialog.dismiss()
                change(index)
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun changeFeature(restricted: Boolean = true, change: android.content.SharedPreferences.Editor.() -> Unit) {
        if (restricted && !AccessUi.require(this)) return
        work(block = {
            check(!restricted || DeviceAccess.allowed)
            check(featurePrefs().edit().apply(change).commit())
            SkipPolicy.changed()
        }) { refresh() }
    }
}
