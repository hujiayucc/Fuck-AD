package com.hujiayucc.hook.ui.activity

import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.observeAccess

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.content.SharedPreferences
import android.os.Bundle
import android.view.Menu
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.autoskip.AutoSkipAppMode
import com.hujiayucc.hook.autoskip.AutoSkipSettings
import com.hujiayucc.hook.databinding.ActivityAutoSkipAppListBinding
import com.hujiayucc.hook.ui.adapter.AutoSkipAppAdapter
import com.hujiayucc.hook.utils.LanguageUtils
import io.github.libxposed.service.XposedService
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import java.text.Collator
import java.util.Comparator
import java.util.Locale

class AutoSkipAppListActivity : BaseActivity<ActivityAutoSkipAppListBinding>() {
    private lateinit var binding: ActivityAutoSkipAppListBinding
    private lateinit var adapter: AutoSkipAppAdapter
    private val disposables = CompositeDisposable()
    private lateinit var boundPreferences: SharedPreferences
    private var allApps: List<AutoSkipAppEntry> = emptyList()
    private var appMode = AutoSkipAppMode.WHITELIST
    private var searchQuery = ""
    private var loadAppsRequestId = 0
    private var filterAppsDisposable: Disposable? = null
    private var filterAppsRequestId = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAutoSkipAppListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        boundPreferences = prefsBridge
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setupAppMode()
        adapter = AutoSkipAppAdapter(
            emptyList(),
            onAppEnabledChanged = { app, enabled -> updateAppEnabled(app, enabled) }
        )
        binding.appList.adapter = adapter
        observeAccess {
            binding.appModeInputLayout.hint = AccessUi.lockedLabel(this, R.string.auto_skip_app_mode)
            adapter.notifyDataSetChanged()
        }
        loadApps()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_sdk, menu)
        val searchItem = menu.findItem(R.id.action_search)
        bindSearchBack(searchItem)
        val searchView = searchItem.actionView as? SearchView
        searchView?.queryHint = getString(R.string.sdk_search_hint)
        searchView?.setQuery(searchQuery, false)
        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchQuery = query.orEmpty().trim()
                refreshApps()
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                searchQuery = newText.orEmpty().trim()
                refreshApps()
                return true
            }
        })
        return true
    }

    override fun onDestroy() {
        disposables.clear()
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        super.onServiceStateChanged(service)
        val current = prefsBridge
        if (boundPreferences === current) return
        boundPreferences = current
        appMode = AutoSkipSettings.appMode(this)
        binding.appModeInput.setText(appModeLabel(appMode), false)
        loadApps()
    }

    private fun setupAppMode() {
        val modes = AutoSkipAppMode.entries
        val labels = modes.map(::appModeLabel)
        appMode = AutoSkipSettings.appMode(this)
        binding.appModeInput.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, labels)
        )
        binding.appModeInput.setText(appModeLabel(appMode), false)
        binding.appModeInput.setOnItemClickListener { _, _, position, _ ->
            if (!AccessUi.require(this)) {
                binding.appModeInput.setText(appModeLabel(appMode), false)
                return@setOnItemClickListener
            }
            val selectedMode = modes[position]
            if (selectedMode == appMode) return@setOnItemClickListener
            appMode = selectedMode
            AutoSkipSettings.setAppMode(this, selectedMode)
            loadApps()
        }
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

    private fun loadApps() {
        val requestId = ++loadAppsRequestId
        filterAppsRequestId++
        filterAppsDisposable?.let { disposables.remove(it) }
        filterAppsDisposable = null
        val mode = appMode
        showLoading()
        disposables.add(
            Observable.fromCallable { buildApps(mode) }
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ apps ->
                    if (requestId != loadAppsRequestId) return@subscribe
                    allApps = apps
                    refreshApps()
                    showList()
                }, { error ->
                    if (requestId != loadAppsRequestId) return@subscribe
                    Toast.makeText(this, error.message ?: getString(R.string.data_load_failed, ""), Toast.LENGTH_LONG).show()
                    showList()
                })
        )
    }

    private fun refreshApps() {
        val requestId = ++filterAppsRequestId
        val currentApps = allApps
        val query = searchQuery.trim()
        filterAppsDisposable?.let { disposables.remove(it) }
        val disposable = Observable.fromCallable {
            currentApps.filterAndSort(query)
        }
            .subscribeOn(Schedulers.computation())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ filteredApps ->
                if (requestId != filterAppsRequestId) return@subscribe
                adapter.updateData(filteredApps)
            }, { error ->
                if (requestId != filterAppsRequestId) return@subscribe
                Toast.makeText(this, error.message ?: getString(R.string.data_load_failed, ""), Toast.LENGTH_LONG).show()
            })
        filterAppsDisposable = disposable
        disposables.add(disposable)
    }

    private fun List<AutoSkipAppEntry>.filterAndSort(query: String): List<AutoSkipAppEntry> {
        val filtered = if (query.isEmpty()) {
            this
        } else {
            filter { app -> app.matchesSearchQuery(query) }
        }
        return filtered.sortedWith(createAppComparator())
    }

    private fun updateAppEnabled(app: AutoSkipAppEntry, listed: Boolean) {
        allApps = allApps.map { if (it.packageName == app.packageName) it.copy(enabled = listed) else it }
        refreshApps()
        val mode = appMode
        val preferences = boundPreferences
        disposables.add(
            Observable.fromCallable {
                AutoSkipSettings.setAppListed(preferences, mode, app.packageName, listed)
                true
            }
                .subscribeOn(Schedulers.single())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({}, { error ->
                    if (preferences === boundPreferences && mode == appMode) loadApps()
                    Toast.makeText(this, error.message ?: getString(R.string.data_load_failed, ""), Toast.LENGTH_LONG).show()
                })
        )
    }

    private fun AutoSkipAppEntry.matchesSearchQuery(query: String): Boolean {
        return name.contains(query, ignoreCase = true) || packageName.contains(query, ignoreCase = true)
    }

    private fun buildApps(mode: AutoSkipAppMode): List<AutoSkipAppEntry> {
        val listedPackages = AutoSkipSettings.appPackages(this, mode)
        return packageManager.getInstalledApplications(0)
            .asSequence()
            .filter { appInfo ->
                mode == AutoSkipAppMode.BLACKLIST ||
                    (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0
            }
            .filter { appInfo -> appInfo.packageName != packageName }
            .map { appInfo ->
                AutoSkipAppEntry(
                    name = LanguageUtils.localizedAppLabel(this, appInfo),
                    packageName = appInfo.packageName,
                    icon = getAppIcon(appInfo.packageName),
                    enabled = listedPackages.contains(appInfo.packageName)
                )
            }
            .sortedWith(createAppComparator())
            .toList()
    }

    private fun createAppComparator(): Comparator<AutoSkipAppEntry> {
        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.PRIMARY
        }
        return Comparator { first, second ->
            val enabledCompare = first.enabledSortValue.compareTo(second.enabledSortValue)
            if (enabledCompare != 0) {
                enabledCompare
            } else {
                val nameCompare = collator.compare(first.name, second.name)
                if (nameCompare != 0) nameCompare else first.packageName.compareTo(second.packageName, ignoreCase = true)
            }
        }
    }

    @SuppressLint("UseCompatLoadingForDrawables")
    private fun getAppIcon(packageName: String): Drawable {
        return runCatching { packageManager.getApplicationIcon(packageName) }
            .getOrDefault(resources.getDrawable(R.mipmap.ic_default, null))
    }

    private fun showLoading() {
        binding.progressBar.visibility = View.VISIBLE
        binding.textView.visibility = View.VISIBLE
        binding.appList.visibility = View.GONE
    }

    private fun showList() {
        binding.progressBar.visibility = View.GONE
        binding.textView.visibility = View.GONE
        binding.appList.visibility = View.VISIBLE
    }
}

data class AutoSkipAppEntry(
    val name: String,
    val packageName: String,
    val icon: Drawable,
    val enabled: Boolean
) {
    val enabledSortValue: Int
        get() = if (enabled) 0 else 1
}
