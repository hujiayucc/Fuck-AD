package com.hujiayucc.hook.ui.activity

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import com.hujiayucc.hook.author.Author
import com.hujiayucc.hook.author.DeviceIdentity
import com.hujiayucc.hook.autoskip.AutoSkipAccessibilityService
import com.hujiayucc.hook.autoskip.FeatureHub
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.databinding.ActivityMainBinding
import com.hujiayucc.hook.ui.dashboard.DashboardApi
import com.hujiayucc.hook.ui.dashboard.DashboardApp
import com.hujiayucc.hook.ui.dashboard.DashboardApps
import com.hujiayucc.hook.ui.dashboard.DashboardHttpException
import com.hujiayucc.hook.ui.dashboard.DashboardOnline
import com.hujiayucc.hook.ui.dashboard.DashboardPanels
import com.hujiayucc.hook.ui.dashboard.DashboardRelease
import com.hujiayucc.hook.ui.dashboard.DashboardSettings
import com.hujiayucc.hook.ui.dashboard.DashboardUpdates
import com.hujiayucc.hook.ui.dashboard.UpdateProblem
import com.hujiayucc.hook.ui.dashboard.action
import com.hujiayucc.hook.ui.dashboard.dashboardColumn
import com.hujiayucc.hook.ui.dashboard.dp
import com.hujiayucc.hook.ui.dashboard.text
import com.hujiayucc.hook.utils.LanguageUtils
import com.hujiayucc.hook.utils.PrivilegedPermissionGrantor
import com.hujiayucc.hook.utils.PrivilegedPermissionGrantor.GrantResult
import io.github.libxposed.service.XposedService
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.schedulers.Schedulers
import rikka.shizuku.Shizuku
import java.io.File
import org.json.JSONObject
import java.text.DateFormat
import java.util.*

class MainActivity : BaseActivity<ActivityMainBinding>() {
    private lateinit var binding: ActivityMainBinding
    private val disposables = CompositeDisposable()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var author: Author? = null
    private lateinit var appListAdapter: DashboardApps
    private lateinit var panels: DashboardPanels
    private lateinit var online: DashboardOnline
    private lateinit var api: DashboardApi
    private lateinit var updates: DashboardUpdates
    private var appsLoaded = false
    private var packagesChanged = false
    private var currentTab = R.id.dashboard_tab_home
    private var nightMode = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var onlineAvailable: Boolean? = null
    private var unread = 0
    private var signedIn = false
    private var refreshOnlineInProgress = false
    private var refreshOnlineAgain = false
    private var lastOnlineRefresh = 0L
    private var observedCredentialStore: CredentialStore? = null
    private var snapshot: JSONObject? = null
    private var summaryPending = false
    private var registeredPackagesReceiver = false
    private var verifiedApk: File? = null
    private var downloadPending = false
    private val saveUpdate = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { destination ->
        val source = verifiedApk ?: return@registerForActivityResult
        verifiedApk = null
        if (destination == null) {
            deleteCachedApk(source)
        } else {
            dashboardOperation(work = {
                try {
                    updates.save(source, destination)
                } finally {
                    source.delete()
                }
            }) { dashboardToast(R.string.dashboard_saved_apk) }
        }
    }
    private val refreshDashboard = object : Runnable {
        override fun run() {
            if (currentTab == R.id.dashboard_tab_home || currentTab == R.id.dashboard_tab_rules) readSummary()
            refreshAccount()
            mainHandler.postDelayed(this, DASHBOARD_REFRESH_MS)
        }
    }
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_REPLACED -> {
                    packagesChanged = true
                    if (currentTab == R.id.dashboard_tab_apps) loadAppList(force = true)
                }
            }
        }
    }
    private var identityResolutionStarted = false
    private var appListLoading = false
    private var autoGrantInProgress = false
    private var notificationPermissionRequestInProgress = false
    private var shizukuListenersRegistered = false
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == PrivilegedPermissionGrantor.SHIZUKU_PERMISSION_REQUEST_CODE) {
            runAutoGrantQueryAllPackages()
        }
    }
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (currentTab == R.id.dashboard_tab_apps) loadAppList(force = true)
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        autoGrantInProgress = false
    }

    // QUERY_ALL_PACKAGES is handled by Shizuku/root AppOps instead of runtime permission APIs.

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        api = DashboardApi(this)
        online = DashboardOnline(this, api)
        updates = DashboardUpdates(this, api)
        verifiedApk = savedInstanceState?.getString(KEY_VERIFIED_APK)?.let(::File)?.takeIf { file ->
            file.parentFile == File(cacheDir, "verified_updates")
        }
        panels = DashboardPanels(this, online)
        appListAdapter = DashboardApps(::launchPackage, ::showAppDetails) { empty ->
            binding.dashboardAppEmpty.setText(R.string.dashboard_empty)
            binding.dashboardAppEmpty.isVisible = empty
        }
        initializeUI()
        val startTab = savedInstanceState?.getInt(KEY_DASHBOARD_TAB, R.id.dashboard_tab_home) ?: R.id.dashboard_tab_home
        binding.dashboardNavigation.selectedItemId = startTab
        showTab(startTab)
        if (savedInstanceState == null) {
            if (intent.action in dashboardActions) handleDashboardIntent(intent)
            else panels.onboarding(first = true)
        }
    }

    override fun onStart() {
        super.onStart()
        registeredPackagesReceiver = runCatching {
            ContextCompat.registerReceiver(this, packageReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.getOrDefault(false)
        mainHandler.removeCallbacks(refreshDashboard)
        mainHandler.post(refreshDashboard)
        registerShizukuListeners()
        refreshStatus()
    }

    private fun initializeAuthor() {
        if (identityResolutionStarted) return

        identityResolutionStarted = true
        resolveDeviceIdentity()
    }

    private fun resolveDeviceIdentity() {
        val startingService = service
        disposables.add(Observable.fromCallable {
            val identity = runCatching { DeviceIdentity.resolve(applicationContext) }
                .getOrElse { DeviceIdentity.fallback(applicationContext) }
            Triple(identity.id, prefsBridge, api.rejectedCurrentToken())
        }.subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ (id, prefs, rejected) ->
            identityResolutionStarted = false
            if (isFinishing || isDestroyed || author != null) return@subscribe
            if (service !== startingService) {
                initializeAuthor()
                return@subscribe
            }
            author = createAuthor(prefs, id).also { if (rejected) it.logout() }
            refreshAccount(force = true)
        }, {
            identityResolutionStarted = false
            dashboardToast(R.string.dashboard_failure)
        }))
    }

    private fun refreshStatus() {
        val currentService = service
        if (currentService == null) {
            binding.mainFramework.isVisible = false
            binding.mainImgStatus.setImageResource(R.drawable.ic_warn)
            binding.mainStatus.setText(R.string.not_active)
        } else {
            updateFrameworkStatus(currentService.frameworkName, currentService.apiVersion)
        }
    }

    private fun initializeUI() {
        setSupportActionBar(binding.toolbar)
        with(binding) {
            mainActiveStatus.background = AppCompatResources.getDrawable(
                this@MainActivity, R.drawable.bg_header
            )
            mainVersion.text = getString(R.string.main_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString())
            mainDate.text = getString(R.string.build_time, DateFormat.getDateTimeInstance().format(Date(BuildConfig.BUILD_TIME)))
            mainActiveStatus.setOnClickListener { dashboardCheckUpdate() }
            appList.adapter = appListAdapter
            dashboardAppSearch.doAfterTextChanged(appListAdapter::search)
            dashboardNavigation.setOnItemSelectedListener { item ->
                showTab(item.itemId)
                true
            }
            val filterButton = com.google.android.material.button.MaterialButton(
                this@MainActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                setText(R.string.dashboard_filter)
                setOnClickListener { showAppFilters() }
            }
            val sdkButton = com.google.android.material.button.MaterialButton(
                this@MainActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                setText(R.string.sdks)
                setOnClickListener { openSdk() }
            }
            val refreshButton = com.google.android.material.button.MaterialButton(
                this@MainActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                setText(R.string.dashboard_refresh)
                setOnClickListener { loadAppList(force = true) }
            }
            listOf(filterButton, sdkButton, refreshButton).forEach { button ->
                dashboardAppActions.addView(button, android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) })
            }
        }
        panels.renderHome(binding.dashboardHomeContent, null)
        panels.renderRules(binding.dashboardRulesContent, null)
        renderAccount()
    }

    private fun registerShizukuListeners() {
        if (shizukuListenersRegistered) return
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(shizukuBinderDeadListener) }
        shizukuListenersRegistered = true
    }

    private fun updateFrameworkStatus(name: String, apiLevel: Int) {
        with(binding) {
            mainImgStatus.setImageResource(R.drawable.ic_success)
            mainStatus.text = getString(R.string.is_active)
            mainFramework.visibility = View.VISIBLE
            mainFramework.text = getString(R.string.main_framework).format(name, "API $apiLevel")
        }
    }

    private fun checkPermissions() {
        when {
            hasQueryAllPackagesPermission() -> {
                loadAppList(force = true)
                dashboardToast(R.string.dashboard_saved)
            }
            autoGrantInProgress -> Unit
            else -> tryAutoGrantQueryAllPackages()
        }
    }

    private fun hasQueryAllPackagesPermission(): Boolean {
        return PrivilegedPermissionGrantor.hasQueryAllPackages(this)
    }

    private fun tryAutoGrantQueryAllPackages() {
        if (PrivilegedPermissionGrantor.requestShizukuPermissionIfNeeded()) {
            handleAutoGrantResult(GrantResult.WAITING_FOR_SHIZUKU)
            return
        }
        runAutoGrantQueryAllPackages()
    }

    private fun runAutoGrantQueryAllPackages() {
        autoGrantInProgress = true
        disposables.add(
            Observable.fromCallable {
                PrivilegedPermissionGrantor.ensureQueryAllPackages(applicationContext)
            }.subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                .subscribe({ result ->
                    handleAutoGrantResult(result)
                }, {
                    handleAutoGrantResult(GrantResult.FAILED)
                })
        )
    }

    private fun handleAutoGrantResult(result: GrantResult) {
        autoGrantInProgress = false
        when {
            result == GrantResult.GRANTED || hasQueryAllPackagesPermission() -> {
                loadAppList(force = true)
            }

            result == GrantResult.WAITING_FOR_SHIZUKU -> Unit

            else -> {
                showEssentialPermissionSettingsGuide()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUTO_SKIP_POST_NOTIFICATIONS) {
            notificationPermissionRequestInProgress = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && isAutoSkipAccessibilityServiceEnabled()) {
                AutoSkipAccessibilityService.refreshRunningNotification(this)
                scheduleAutoSkipNotificationRefresh()
            }
        }
        if (requestCode == REQUEST_MESSAGE_NOTIFICATIONS &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) refreshAccount(force = true)
    }

    private fun loadAppList(force: Boolean = false) {
        if (appListLoading || (!force && appsLoaded && !packagesChanged)) return
        appListLoading = true
        packagesChanged = false
        if (!appsLoaded) {
            binding.dashboardAppEmpty.isVisible = true
            binding.dashboardAppEmpty.setText(R.string.dashboard_loading)
        }
        disposables.add(Observable.fromCallable { DashboardApp.load(applicationContext) }
            .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ list ->
                appListLoading = false
                appsLoaded = true
                appListAdapter.update(list)
                appListAdapter.refreshScope()
                if (packagesChanged && currentTab == R.id.dashboard_tab_apps) loadAppList(force = true)
            }, { error ->
                appListLoading = false
                binding.dashboardAppEmpty.setText(R.string.dashboard_failure)
                showDataLoadError(error)
            }))
    }

    private fun showEssentialPermissionSettingsGuide() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.permission_denied_forever_title)
            .setMessage(R.string.permission_denied_forever_message).setPositiveButton(R.string.open_settings) { _, _ ->
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(
                        this, getString(R.string.settings_open_failed), Toast.LENGTH_LONG
                    ).show()
                }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun showDataLoadError(error: Throwable) {
        Log.e(TAG, getString(R.string.data_load_failed, error.localizedMessage), error)
        Toast.makeText(
            this, getString(R.string.data_load_failed, error.localizedMessage), Toast.LENGTH_LONG
        ).show()
    }

    override fun onStop() {
        mainHandler.removeCallbacks(refreshDashboard)
        if (registeredPackagesReceiver) {
            unregisterReceiver(packageReceiver)
            registeredPackagesReceiver = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
        mainHandler.removeCallbacksAndMessages(null)
        appListAdapter.close()
        if (!isChangingConfigurations) verifiedApk?.let(::deleteCachedApk)
        author?.close()
        disposables.clear()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshAutoSkipNotificationIfNeeded()
        if (currentTab == R.id.dashboard_tab_apps) loadAppList()
        dashboardReportVersion()
    }

    private fun refreshAutoSkipNotificationIfNeeded() {
        val accessibilityEnabled = isAutoSkipAccessibilityServiceEnabled()
        if (!accessibilityEnabled && snapshot?.optBoolean("enabled") != true) return
        if (!requestAutoSkipNotificationPermissionIfNeeded()) return
        if (accessibilityEnabled) {
            AutoSkipAccessibilityService.refreshRunningNotification(this)
            scheduleAutoSkipNotificationRefresh()
        }
    }

    private fun requestAutoSkipNotificationPermissionIfNeeded(): Boolean {
        if (canPostAutoSkipNotification()) return true
        if (!notificationPermissionRequestInProgress) {
            notificationPermissionRequestInProgress = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_AUTO_SKIP_POST_NOTIFICATIONS)
        }
        return false
    }

    private fun canPostAutoSkipNotification(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun scheduleAutoSkipNotificationRefresh() {
        mainHandler.postDelayed({
            if (isAutoSkipAccessibilityServiceEnabled() && canPostAutoSkipNotification()) {
                AutoSkipAccessibilityService.refreshRunningNotification(this)
            }
        }, AUTO_SKIP_NOTIFICATION_REFRESH_DELAY_MS)
    }

    private fun isAutoSkipAccessibilityServiceEnabled(): Boolean {
        return AutoSkipAccessibilityService.isRuntimeConnected(this)
    }

    private fun updateLanguageSelection(menu: Menu, languageTag: String) {
        val menuItemId = when (languageTag) {
            "system" -> R.id.menu_language_system
            Locale.ENGLISH.toLanguageTag() -> R.id.menu_language_en
            Locale.SIMPLIFIED_CHINESE.toLanguageTag() -> R.id.menu_language_zh_cn
            Locale.TRADITIONAL_CHINESE.toLanguageTag() -> R.id.menu_language_zh_tr
            else -> R.id.menu_language_system
        }
        menu.findItem(menuItemId)?.isChecked = true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        prefsBridge.getString(LANGUAGE_PREF_KEY, "system")?.let { updateLanguageSelection(menu, it) }
        menu.findItem(R.id.menu_hide_from_recents)?.isChecked =
            RecentTaskController.isHideFromRecentsEnabled(this)
        menu.findItem(R.id.menu_click_info)?.isChecked = prefsBridge.getBoolean("clickInfo", false)
        menu.findItem(R.id.menu_stack_track)?.isChecked = prefsBridge.getBoolean("stackTrack", false)
        menu.findItem(R.id.menu_error_log)?.isChecked = prefsBridge.getBoolean("errorLog", false)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    private fun saveLanguage(locale: Locale? = null) {
        val languageTag = locale?.toLanguageTag() ?: "system"
        prefsBridge.edit(commit = true) { putString(LANGUAGE_PREF_KEY, languageTag) }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_minimize -> {
                RecentTaskController.applyConfiguredState(this)
                moveTaskToBack(true)
                true
            }

            R.id.menu_hide_from_recents -> {
                val enabled = !item.isChecked
                RecentTaskController.setHideFromRecentsEnabled(this, enabled)
                item.isChecked = enabled
                true
            }

            R.id.menu_logout -> {
                dashboardSignOut()
                true
            }

            R.id.menu_join_qq_group -> {
                val url = "https://qm.qq.com/q/ACNWVPbfq0"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    data = url.toUri()
                }
                startActivity(intent)
                true
            }


            R.id.menu_click_info -> {
                prefsBridge.edit { putBoolean("clickInfo", !item.isChecked) }
                item.isChecked = !item.isChecked
                true
            }

            R.id.menu_stack_track -> {
                prefsBridge.edit { putBoolean("stackTrack", !item.isChecked) }
                item.isChecked = !item.isChecked
                true
            }

            R.id.menu_language_system -> {
                item.isChecked = true
                saveLanguage()
                LanguageUtils.resetToSystemLanguage(this)
                true
            }

            R.id.menu_language_en -> {
                item.isChecked = true
                saveLanguage(Locale.ENGLISH)
                LanguageUtils.setAppLanguage(this, Locale.ENGLISH)
                true
            }

            R.id.menu_language_zh_cn -> {
                item.isChecked = true
                saveLanguage(Locale.SIMPLIFIED_CHINESE)
                LanguageUtils.setAppLanguage(this, Locale.SIMPLIFIED_CHINESE)
                true
            }

            R.id.menu_language_zh_tr -> {
                item.isChecked = true
                saveLanguage(Locale.TRADITIONAL_CHINESE)
                LanguageUtils.setAppLanguage(this, Locale.TRADITIONAL_CHINESE)
                true
            }

            R.id.menu_sdk -> {
                openSdk()
                true
            }

            R.id.menu_auto_skip_rules -> {
                dashboardOpenRules()
                true
            }

            R.id.menu_error_log -> {
                prefsBridge.edit { putBoolean("errorLog", !item.isChecked) }
                item.isChecked = !item.isChecked
                true
            }

            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onServiceStateChanged(service: XposedService?) {
        val serviceChanged = this.service !== service
        super.onServiceStateChanged(service)
        if (::appListAdapter.isInitialized) appListAdapter.refreshScope()
        if (!::binding.isInitialized || isFinishing || isDestroyed) return
        val activeAuthor = author
        if (serviceChanged && activeAuthor != null) {
            activeAuthor.close()
            author = null
            dashboardOperation(work = { prefsBridge }) { current ->
                if (this.service === service && author == null) {
                    author = createAuthor(current, activeAuthor.deviceId)
                }
            }
        }
        refreshStatus()
        refreshAccount(force = true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val newMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (newMode != nightMode) {
            nightMode = newMode
            recreate()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_DASHBOARD_TAB, currentTab)
        verifiedApk?.let { outState.putString(KEY_VERIFIED_APK, it.absolutePath) }
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDashboardIntent(intent)
    }

    private fun handleDashboardIntent(intent: Intent) {
        when (intent.action) {
            ACTION_OPEN_FEEDBACK -> {
                val packageName = intent.getStringExtra("packageName").orEmpty()
                online.feedback(packageName, intent.getStringExtra("ruleId"))
            }
            ACTION_OPEN_MESSAGES -> {
                binding.dashboardNavigation.selectedItemId = R.id.dashboard_tab_profile
                online.messages()
            }
            ACTION_OPEN_UPDATES -> dashboardCheckUpdate()
            ACTION_OPEN_PRIVACY -> FeatureHub.openPrivacy(this)
        }
        if (intent.action in dashboardActions) intent.action = null
    }

    private fun showTab(item: Int) {
        if (item !in dashboardTabs) return
        currentTab = item
        binding.dashboardHome.isVisible = item == R.id.dashboard_tab_home
        binding.dashboardApps.isVisible = item == R.id.dashboard_tab_apps
        binding.dashboardRules.isVisible = item == R.id.dashboard_tab_rules
        binding.dashboardAccount.isVisible = item == R.id.dashboard_tab_profile
        val label = binding.dashboardNavigation.menu.findItem(item)?.title
        if (item != R.id.dashboard_tab_home) {
            supportActionBar?.title = label
        } else {
            supportActionBar?.setTitle(R.string.app_name)
        }
        if (item != R.id.dashboard_tab_apps) {
            binding.dashboardAppSearch.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(binding.dashboardAppSearch.windowToken, 0)
        }
        when (item) {
            R.id.dashboard_tab_apps -> loadAppList()
            R.id.dashboard_tab_home, R.id.dashboard_tab_rules -> readSummary()
            R.id.dashboard_tab_profile -> refreshAccount(force = true)
        }
    }

    private fun showAppFilters() {
        val filters = DashboardApps.Filter.entries
        MaterialAlertDialogBuilder(this).setTitle(R.string.dashboard_filter)
            .setSingleChoiceItems(filters.map { getString(it.label) }.toTypedArray(), filters.indexOf(appListAdapter.filter)) { dialog, index ->
                appListAdapter.filter(filters[index])
                dialog.dismiss()
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun launchPackage(app: DashboardApp) {
        val launch = packageManager.getLaunchIntentForPackage(app.packageName)
        if (launch != null) runCatching { startActivity(launch) }.onFailure { dashboardToast(R.string.dashboard_failure) }
        else showAppDetails(app)
    }

    private fun showAppDetails(app: DashboardApp) {
        val dialogContent = dashboardColumn().apply {
            setPadding(dp(20), 0, dp(20), dp(12))
            text(app.packageName)
            if (app.installed) text(app.installedVersion ?: app.versionCode.toString())
            if (app.installed && packageManager.getLaunchIntentForPackage(app.packageName) != null) {
                action(R.string.dashboard_open_app) { launchPackage(app) }
            }
            action(R.string.dashboard_app_config) { FeatureHub.openApp(this@MainActivity, app.packageName) }
            if (app.installed) action(R.string.dashboard_submit) { online.submit(app) }
            action(R.string.dashboard_feedback) { online.feedback(app.packageName, null) }
        }
        MaterialAlertDialogBuilder(this).setTitle(app.label).setView(dialogContent)
            .setPositiveButton(R.string.close, null).show()
    }

    internal fun dashboardAppPermission() = checkPermissions()

    internal fun dashboardFrameworkConnected() = service != null

    internal fun dashboardOpenRules() {
        preparePreviousPagePreview(AutoSkipRulesActivity::class.java)
        startActivity(Intent(this, AutoSkipRulesActivity::class.java))
    }

    private fun openSdk() {
        preparePreviousPagePreview(SDKActivity::class.java)
        startActivity(Intent(this, SDKActivity::class.java))
    }

    private fun createAuthor(prefs: SharedPreferences, deviceId: String) = Author(
        this, prefs, deviceId,
        beforeSessionChange = ::forgetCloud,
        onSessionChanged = {
            online.clearNotification(reset = true)
            refreshAccount(force = true)
        }
    )

    private fun forgetCloud() {
        contentResolver.call(FeatureHub.bridge, "forgetCloud", null, null)
    }

    internal fun dashboardSignIn() {
        val activeAuthor = author
        if (activeAuthor == null) {
            initializeAuthor()
        } else if (!signedIn) {
            activeAuthor.logout()
        }
    }

    internal fun dashboardSignOut() {
        val initialStore = author?.prefs
        author?.close()
        author = null
        dashboardOperation(work = {
            val currentStore = prefsBridge
            Author.clearSession(currentStore, ::forgetCloud)
            if (initialStore != null && initialStore !== currentStore) {
                Author.clearSession(initialStore, ::forgetCloud)
            }
        }) {
            signedIn = false
            unread = 0
            online.clearNotification(reset = true)
            renderAccount()
            refreshAccount(force = true)
        }
    }

    internal fun dashboardRequestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !canPostAutoSkipNotification()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_MESSAGE_NOTIFICATIONS)
        } else {
            refreshAccount(force = true)
        }
    }

    internal fun dashboardClearNotifications() = online.clearNotification()

    internal fun dashboardMessagesUpdated() = refreshAccount(force = true)

    private fun renderAccount() = panels.renderAccount(binding.dashboardAccountContent, signedIn, unread, onlineAvailable)

    private fun refreshAccount(force: Boolean = false) {
        if (refreshOnlineInProgress) {
            refreshOnlineAgain = refreshOnlineAgain || force
            return
        }
        if (!force && lastOnlineRefresh != 0L &&
            android.os.SystemClock.elapsedRealtime() - lastOnlineRefresh < 30_000L) return
        refreshOnlineInProgress = true
        disposables.add(Observable.fromCallable {
            val current = prefsBridge
            val currentToken = api.token
            val previous = observedCredentialStore
            observedCredentialStore = CredentialStore(current, currentToken)
            if (previous != null && previous.preferences !== current && previous.token != null &&
                previous.token != currentToken
            ) runCatching(::forgetCloud)
            val available = runCatching { api.supported() }.getOrNull()
            val latest = if (available == true && api.token != null) {
                runCatching { online.fetchUnread() }.getOrNull()
            } else null
            Triple(available, api.token != null, latest)
        }.subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ (available, loggedIn, latest) ->
            refreshOnlineInProgress = false
            lastOnlineRefresh = android.os.SystemClock.elapsedRealtime()
            if (refreshOnlineAgain) {
                refreshOnlineAgain = false
                refreshAccount(force = true)
                return@subscribe
            }
            val latestUnread = if (loggedIn) latest?.first ?: unread else 0
            if (onlineAvailable != available || signedIn != loggedIn || unread != latestUnread) {
                onlineAvailable = available
                signedIn = loggedIn
                unread = latestUnread
                renderAccount()
            }
            if (latest != null && unread > 0 && loggedIn) online.notifyUnread(unread, latest.second)
            else if (!loggedIn || latest?.first == 0) online.clearNotification()
        }, {
            refreshOnlineInProgress = false
            refreshOnlineAgain = false
        }))
    }

    private fun readSummary() {
        if (summaryPending) return
        summaryPending = true
        disposables.add(Observable.fromCallable { FeatureHub.summary(applicationContext) }
            .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ data ->
                summaryPending = false
                if (snapshot?.toString() != data.toString()) {
                    val newlyEnabled = data.optBoolean("enabled") && snapshot?.optBoolean("enabled") != true
                    snapshot = data
                    if (newlyEnabled && hasWindowFocus() && !canPostAutoSkipNotification()) {
                        refreshAutoSkipNotificationIfNeeded()
                    }
                    panels.renderHome(binding.dashboardHomeContent, data)
                    panels.renderRules(binding.dashboardRulesContent, data)
                }
            }, { summaryPending = false }))
    }

    internal fun dashboardReportVersion() {
        disposables.add(Observable.fromCallable { api.reportVersionIfAllowed() }
            .subscribeOn(Schedulers.io()).subscribe({}, {}))
    }

    internal fun dashboardCheckUpdate() {
        if (downloadPending) return
        val channel = DashboardSettings.channel(this)
        dashboardOperation(work = { UpdateCheck(updates.latest(channel)) }) { result ->
            val release = result.release
            if (release == null) {
                dashboardToast(com.hujiayucc.hook.author.R.string.already_latest_version)
            } else {
                MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.dashboard_find_update, release.versionName, release.versionCode))
                    .setMessage(release.notes)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.dashboard_download_verify) { _, _ ->
                        if (downloadPending) return@setPositiveButton
                        downloadPending = true
                        disposables.add(Observable.fromCallable { updates.download(release) }
                            .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ file ->
                            downloadPending = false
                            verifiedApk?.let(::deleteCachedApk)
                            verifiedApk = file
                            runCatching { saveUpdate.launch("Fuck-AD-${release.versionCode}.apk") }.onFailure {
                                verifiedApk = null
                                deleteCachedApk(file)
                                dashboardToast(R.string.dashboard_failure)
                            }
                        }, { error ->
                            downloadPending = false
                            showDashboardError(error)
                        }))
                    }.show()
            }
        }
    }

    private fun deleteCachedApk(file: File) {
        Schedulers.io().scheduleDirect { file.delete() }
    }

    internal fun <T : Any> dashboardOperation(button: View? = null, work: () -> T, complete: (T) -> Unit) {
        button?.isEnabled = false
        disposables.add(Observable.fromCallable(work).subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread()).subscribe({ result ->
                button?.isEnabled = true
                if (!isFinishing && !isDestroyed) complete(result)
            }, { error ->
                button?.isEnabled = true
                if (!isFinishing && !isDestroyed) showDashboardError(error)
            }))
    }

    internal fun dashboardToast(@StringRes message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun showDashboardError(error: Throwable) {
        val message = when (error) {
            is DashboardHttpException -> when (error.status) {
                401 -> R.string.dashboard_login_required
                404, 405, 501, 503 -> R.string.dashboard_service_unavailable
                else -> R.string.dashboard_failure
            }
            is UpdateProblem -> error.messageId
            else -> R.string.dashboard_failure
        }
        dashboardToast(message)
        if (error is DashboardHttpException && error.status == 401) refreshAccount(force = true)
    }

    private data class UpdateCheck(val release: DashboardRelease?)

    private class CredentialStore(val preferences: SharedPreferences, val token: String?)

    companion object {
        const val TAG = "MainActivity"
        const val ACTION_OPEN_FEEDBACK = "com.hujiayucc.hook.OPEN_FEEDBACK"
        const val ACTION_OPEN_MESSAGES = "com.hujiayucc.hook.OPEN_MESSAGES"
        const val ACTION_OPEN_UPDATES = "com.hujiayucc.hook.OPEN_UPDATES"
        const val ACTION_OPEN_PRIVACY = "com.hujiayucc.hook.OPEN_PRIVACY"
        private const val DASHBOARD_REFRESH_MS = 10_000L
        private const val KEY_DASHBOARD_TAB = "dashboard_tab"
        private const val KEY_VERIFIED_APK = "verified_apk"
        private val dashboardActions = setOf(ACTION_OPEN_FEEDBACK, ACTION_OPEN_MESSAGES, ACTION_OPEN_UPDATES, ACTION_OPEN_PRIVACY)
        private val dashboardTabs = setOf(R.id.dashboard_tab_home, R.id.dashboard_tab_apps, R.id.dashboard_tab_rules, R.id.dashboard_tab_profile)
        private const val LANGUAGE_PREF_KEY = "language"
        private const val REQUEST_AUTO_SKIP_POST_NOTIFICATIONS = 2603
        private const val REQUEST_MESSAGE_NOTIFICATIONS = 2604
        private const val AUTO_SKIP_NOTIFICATION_REFRESH_DELAY_MS = 800L
    }
}
