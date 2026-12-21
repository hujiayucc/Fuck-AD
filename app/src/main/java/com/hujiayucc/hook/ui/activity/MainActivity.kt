package com.hujiayucc.hook.ui.activity

import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.observeAccess

import com.hujiayucc.hook.author.access.DeviceAccess

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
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
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ViewModelProvider
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.AccountController
import com.hujiayucc.hook.author.access.AccountHost
import com.hujiayucc.hook.autoskip.FeatureHub
import com.hujiayucc.hook.databinding.ActivityMainBinding
import com.hujiayucc.hook.ui.dashboard.DashboardApi
import com.hujiayucc.hook.ui.dashboard.DashboardApp
import com.hujiayucc.hook.ui.dashboard.DashboardApps
import com.hujiayucc.hook.ui.dashboard.DashboardHttpException
import com.hujiayucc.hook.ui.dashboard.DashboardOnline
import com.hujiayucc.hook.ui.dashboard.DashboardPanels
import com.hujiayucc.hook.ui.dashboard.DashboardRelease
import com.hujiayucc.hook.ui.dashboard.RankingApps
import com.hujiayucc.hook.ui.dashboard.DashboardUpdateChecker
import com.hujiayucc.hook.ui.dashboard.DashboardUpdates
import com.hujiayucc.hook.ui.dashboard.UpdateProblem
import com.hujiayucc.hook.ui.dashboard.ProfileRow
import com.hujiayucc.hook.ui.dashboard.dashboardScroll
import com.hujiayucc.hook.ui.dashboard.dashboardColumn
import com.hujiayucc.hook.ui.dashboard.dp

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
import java.util.Date

class MainActivity : BaseActivity<ActivityMainBinding>(), AccountHost {
    private lateinit var binding: ActivityMainBinding
    private val disposables = CompositeDisposable()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val account = AccountController(
        this, ::forgetCloud,
        onAccountChanged = { signedOut ->
            if (signedOut) {
                signedIn = false
                unread = 0
                renderAccount()
            }
            online.clearNotification(reset = true)
            refreshAccount(force = true)
        },
        onFailure = { dashboardToast(R.string.dashboard_failure) }
    )
    private lateinit var appListAdapter: DashboardApps
    private lateinit var panels: DashboardPanels
    private lateinit var online: DashboardOnline
    private lateinit var api: DashboardApi
    private lateinit var updates: DashboardUpdates
    private lateinit var updateChecker: DashboardUpdateChecker
    private val expireUpdateHint = Runnable { updateChecker.checkIfNeeded() }
    private var releaseDialog: AlertDialog? = null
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

    private var snapshot: JSONObject? = null
    private var summaryPending = false
    private var rankingLoader = RankingApps()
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
                    rankingLoader = RankingApps()
                    if (currentTab == R.id.dashboard_tab_home) readSummary()
                    if (currentTab == R.id.dashboard_tab_apps) loadAppList(force = true)
                }
            }
        }
    }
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
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        applyDashboardInsets()
        setContentView(binding.root)
        nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        api = DashboardApi(this)
        online = DashboardOnline(this, api)
        updates = DashboardUpdates(this, api)
        verifiedApk = savedInstanceState?.getString(KEY_VERIFIED_APK)?.let(::File)?.takeIf { file ->
            file.parentFile == File(cacheDir, "verified_updates")
        }
        panels = DashboardPanels(this, online)
        updateChecker = ViewModelProvider(this)[DashboardUpdateChecker::class.java]
        updateChecker.state.observe(this) { state ->
            if (isFinishing || isDestroyed) return@observe
            mainHandler.removeCallbacks(expireUpdateHint)
            if (state.available != null) {
                // A visible screen can stay open past the offline hint's lifetime.
                mainHandler.postDelayed(expireUpdateHint, state.expiresAt - System.currentTimeMillis())
            }
            panels.showUpdate(state.available)
            updateChecker.takeFeedback()?.fold(::showUpdateResult, ::showDashboardError)
        }
        appListAdapter = DashboardApps(::launchPackage, ::showAppDetails) { empty ->
            binding.dashboardAppEmpty.setText(R.string.dashboard_empty)
            binding.dashboardAppEmpty.isVisible = empty
        }
        initializeUI()
        observeAccess {
            panels.renderHome(binding.dashboardHomeContent, snapshot)
            panels.renderRules(binding.dashboardRulesContent, snapshot)
            appListAdapter.notifyDataSetChanged()
            renderAccount()
            refreshAccount(force = true)
        }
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
        updateChecker.checkIfNeeded()
        // Packages may have changed while the activity was stopped.
        rankingLoader = RankingApps()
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

    private fun applyDashboardInsets() = with(binding) {
        appBar.backdrop = dashboardBody
        dashboardNavigation.backdrop = dashboardBody
        appBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val reserve = bottom - top
            dashboardHome.updatePadding(top = reserve)
            dashboardRules.updatePadding(top = reserve)
            dashboardAccount.updatePadding(top = reserve)
            dashboardApps.updatePadding(top = reserve)
        }
        val bottomGap = dashboardNavigation.paddingBottom
        val listGap = appList.paddingBottom
        dashboardNavigation.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            // Let rows scroll behind the floating bar, with enough space to reveal the last one.
            val reserve = bottom - top
            dashboardHome.updatePadding(bottom = reserve)
            dashboardRules.updatePadding(bottom = reserve)
            dashboardAccount.updatePadding(bottom = reserve)
            appList.updatePadding(bottom = reserve + listGap)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { root, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            root.setPadding(safe.left, safe.top, safe.right, imeBottom)
            dashboardNavigation.updatePadding(bottom = bottomGap + (safe.bottom - imeBottom).coerceAtLeast(0))
            // 避免 Material 底栏再次叠加系统边距。
            WindowInsetsCompat.CONSUMED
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
            searchBox.dashboardAppSearch.doAfterTextChanged(appListAdapter::search)
            dashboardNavigation.setOnItemSelectedListener { item ->
                showTab(item.itemId)
                // The selection pill is painted by the bar itself, outside Material's item views.
                dashboardNavigation.invalidate()
                true
            }
            bindAppFilter()
            dashboardFilterButton.setOnClickListener { showAppFilters() }
            dashboardRefreshButton.setOnClickListener { loadAppList(force = true) }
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
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                FeatureHub.requestNotificationRefresh(this)
            }
        }
        if (requestCode == REQUEST_MESSAGE_NOTIFICATIONS &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) refreshAccount(force = true)
    }

    private fun appLoading(loading: Boolean) {
        appListLoading = loading
        binding.dashboardRefreshButton.isVisible = !loading
        binding.dashboardRefreshProgress.isVisible = loading
    }

    private fun loadAppList(force: Boolean = false) {
        if (appListLoading || (!force && appsLoaded && !packagesChanged)) return
        appLoading(true)
        packagesChanged = false
        if (!appsLoaded) {
            binding.dashboardAppEmpty.isVisible = true
            binding.dashboardAppEmpty.setText(R.string.dashboard_loading)
        }
        disposables.add(Observable.fromCallable { DashboardApp.load(applicationContext) }
            .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ list ->
                appLoading(false)
                appsLoaded = true
                appListAdapter.update(list)
                appListAdapter.refreshScope()
                if (packagesChanged && currentTab == R.id.dashboard_tab_apps) loadAppList(force = true)
            }, { error ->
                appLoading(false)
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
        mainHandler.removeCallbacks(expireUpdateHint)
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
        panels.dismissProfilePanel()
        releaseDialog?.dismiss()
        appListAdapter.close()
        if (!isChangingConfigurations) verifiedApk?.let(::deleteCachedApk)
        account.close()
        disposables.clear()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        account.resume()
        refreshAutoSkipNotificationIfNeeded()
        if (currentTab == R.id.dashboard_tab_apps) loadAppList()
        dashboardReportVersion()
    }

    private fun refreshAutoSkipNotificationIfNeeded() {
        if (!DeviceAccess.allowed) return
        FeatureHub.requestNotificationRefresh(this)
        if (snapshot?.optBoolean("enabled") == true && snapshot?.optBoolean("serviceRequested") == true)
            requestAutoSkipNotificationPermissionIfNeeded()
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

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_minimize -> {
                RecentTaskController.applyConfiguredState(this)
                moveTaskToBack(true)
            }
            R.id.menu_join_qq_group -> startActivity(Intent(Intent.ACTION_VIEW, "https://qm.qq.com/q/ACNWVPbfq0".toUri()))
            R.id.menu_sdk -> openSdk()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onServiceStateChanged(service: XposedService?) {

        super.onServiceStateChanged(service)
        if (::appListAdapter.isInitialized) appListAdapter.refreshScope()
        if (!::binding.isInitialized || isFinishing || isDestroyed) return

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
            AccessUi.ACCOUNT -> binding.dashboardNavigation.selectedItemId = R.id.dashboard_tab_profile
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
            binding.searchBox.dashboardAppSearch.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(binding.searchBox.dashboardAppSearch.windowToken, 0)
        }
        when (item) {
            R.id.dashboard_tab_apps -> loadAppList()
            R.id.dashboard_tab_home, R.id.dashboard_tab_rules -> readSummary()
            R.id.dashboard_tab_profile -> {
                refreshAccount(force = true)
                updateChecker.checkIfNeeded()
            }
        }
    }

    private fun bindAppFilter() {
        val label = getString(appListAdapter.filter.label)
        binding.dashboardFilterButton.apply {
            text = label
            contentDescription = getString(R.string.dashboard_filter) + ", " + label
        }
    }

    private fun showAppFilters() {
        val filters = DashboardApps.Filter.entries
        MaterialAlertDialogBuilder(this).setTitle(R.string.dashboard_filter)
            .setSingleChoiceItems(filters.map { getString(it.label) }.toTypedArray(), filters.indexOf(appListAdapter.filter)) { dialog, index ->
                appListAdapter.filter(filters[index])
                bindAppFilter()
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
            val version = if (app.installed) " · " + (app.installedVersion ?: app.versionCode) else ""
            addView(ProfileRow(context, R.string.dashboard_app_details, detail = app.packageName + version,
                header = true).apply {
                appHeader(app.label, app.icon)
            })
            fun entry(title: Int, icon: Int, action: () -> Unit) {
                addView(ProfileRow(context, title, icon, onClick = action))
            }
            if (app.installed && packageManager.getLaunchIntentForPackage(app.packageName) != null) {
                entry(R.string.dashboard_open_app, R.drawable.dashboard_ic_open) { launchPackage(app) }
            }
            entry(R.string.dashboard_app_config, R.drawable.dashboard_ic_settings) {
                FeatureHub.openApp(this@MainActivity, app.packageName)
            }
            if (app.installed) entry(R.string.dashboard_submit, R.drawable.dashboard_ic_requests) { online.submit(app) }
            entry(R.string.dashboard_feedback, R.drawable.dashboard_ic_feedback) { online.feedback(app.packageName, null) }
        }
        MaterialAlertDialogBuilder(this).setView(dashboardScroll(dialogContent))
            .setPositiveButton(R.string.close, null).show()
    }

    internal fun dashboardAppPermission() = checkPermissions()

    internal fun dashboardFrameworkConnected() = service != null

    internal fun dashboardOpenKeepAlive() {
        preparePreviousPagePreview(AutoSkipRulesActivity::class.java)
        startActivity(Intent(this, AutoSkipRulesActivity::class.java).putExtra("advanced", true))
    }

    internal fun dashboardOpenRules() {
        preparePreviousPagePreview(AutoSkipRulesActivity::class.java)
        startActivity(Intent(this, AutoSkipRulesActivity::class.java))
    }

    private fun openSdk() {
        preparePreviousPagePreview(SDKActivity::class.java)
        startActivity(Intent(this, SDKActivity::class.java))
    }

    private fun forgetCloud() {
        runCatching { contentResolver.call(FeatureHub.bridge, "forgetCloud", null, null) }
            .onFailure { Log.w(TAG, "Cloud session cleanup failed") }
    }

    override fun dashboardSignIn() = account.signIn(signedIn)

    internal fun dashboardSignOut() = account.signOut()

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
        val loader = rankingLoader
        disposables.add(Observable.fromCallable {
            val data = FeatureHub.summary(applicationContext)
            data to loader.load(applicationContext, data)
        }.subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe({ (data, apps) ->
                summaryPending = false
                if (loader !== rankingLoader) {
                    readSummary()
                    return@subscribe
                }
                if (panels.rankingApps !== apps || snapshot?.toString() != data.toString()) {
                    panels.rankingApps = apps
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

    internal fun dashboardChannelChanged() {
        updateChecker.onChannelChanged()
    }

    internal fun dashboardCheckUpdate() {
        if (!downloadPending && releaseDialog == null) updateChecker.checkNow()
    }

    private fun showUpdateResult(release: DashboardRelease?) {
        if (release == null) {
            dashboardToast(AuthorR.string.already_latest_version)
            return
        }
        releaseDialog = MaterialAlertDialogBuilder(this)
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
            }
            .setOnDismissListener { releaseDialog = null }
            .show()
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
                401 -> AuthorR.string.dashboard_login_required
                404, 405, 501, 503 -> R.string.dashboard_service_unavailable
                else -> R.string.dashboard_failure
            }
            is UpdateProblem -> error.messageId
            else -> R.string.dashboard_failure
        }
        dashboardToast(message)
        if (error is DashboardHttpException && error.status == 401) refreshAccount(force = true)
    }

    companion object {
        const val TAG = "MainActivity"
        const val ACTION_OPEN_FEEDBACK = "com.hujiayucc.hook.OPEN_FEEDBACK"
        const val ACTION_OPEN_MESSAGES = "com.hujiayucc.hook.OPEN_MESSAGES"
        const val ACTION_OPEN_UPDATES = "com.hujiayucc.hook.OPEN_UPDATES"
        const val ACTION_OPEN_PRIVACY = "com.hujiayucc.hook.OPEN_PRIVACY"
        private const val DASHBOARD_REFRESH_MS = 10_000L
        private const val KEY_DASHBOARD_TAB = "dashboard_tab"
        private const val KEY_VERIFIED_APK = "verified_apk"
        private val dashboardActions = setOf(AccessUi.ACCOUNT, ACTION_OPEN_FEEDBACK, ACTION_OPEN_MESSAGES, ACTION_OPEN_UPDATES, ACTION_OPEN_PRIVACY)
        private val dashboardTabs = setOf(R.id.dashboard_tab_home, R.id.dashboard_tab_apps, R.id.dashboard_tab_rules, R.id.dashboard_tab_profile)
        private const val REQUEST_AUTO_SKIP_POST_NOTIFICATIONS = 2603
        private const val REQUEST_MESSAGE_NOTIFICATIONS = 2604
    }
}
