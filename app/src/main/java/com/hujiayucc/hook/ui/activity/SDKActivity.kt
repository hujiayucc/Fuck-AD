package com.hujiayucc.hook.ui.activity

import com.hujiayucc.hook.author.access.observeAccess

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.Menu
import android.view.View
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.SdkScanner
import com.hujiayucc.hook.databinding.ActivitySdkBinding
import com.hujiayucc.hook.ui.adapter.AppListAdapter2
import com.hujiayucc.hook.utils.PrivilegedPermissionGrantor
import com.hujiayucc.hook.utils.PrivilegedPermissionGrantor.GrantResult
import io.github.libxposed.service.XposedService
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.schedulers.Schedulers
import rikka.shizuku.Shizuku
import kotlin.math.max

class SDKActivity : BaseActivity<ActivitySdkBinding>() {
    private lateinit var binding: ActivitySdkBinding
    private lateinit var progressBar: ProgressBar
    private lateinit var listView: ListView
    private lateinit var textView: TextView
    private val disposables = CompositeDisposable()
    private lateinit var adapter: AppListAdapter2
    private var autoGrantInProgress = false
    private var sdkItemsLoading = false
    private var sdkItemsLoadStarted = false
    private var shizukuListenersRegistered = false
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == PrivilegedPermissionGrantor.SHIZUKU_PERMISSION_REQUEST_CODE) {
            runAutoGrantQueryAllPackages()
        }
    }
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        ensurePermissionAndLoadSdkItems()
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        autoGrantInProgress = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySdkBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        progressBar = binding.progressBar
        listView = binding.appList
        textView = binding.textView
        adapter = AppListAdapter2(emptyList())

        listView.adapter = adapter
        observeAccess { adapter.notifyDataSetChanged() }
        hideListView()
        registerShizukuListeners()
        ensurePermissionAndLoadSdkItems()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun registerShizukuListeners() {
        if (shizukuListenersRegistered) return
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(shizukuBinderDeadListener) }
        shizukuListenersRegistered = true
    }

    private fun ensurePermissionAndLoadSdkItems() {
        if (sdkItemsLoadStarted || sdkItemsLoading) return
        when {
            PrivilegedPermissionGrantor.hasQueryAllPackages(this) -> loadSdkItems()
            autoGrantInProgress -> Unit
            PrivilegedPermissionGrantor.requestShizukuPermissionIfNeeded() -> handleAutoGrantResult(GrantResult.WAITING_FOR_SHIZUKU)
            else -> runAutoGrantQueryAllPackages()
        }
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
            result == GrantResult.GRANTED || PrivilegedPermissionGrantor.hasQueryAllPackages(this) -> {
                loadSdkItems()
            }

            result == GrantResult.WAITING_FOR_SHIZUKU -> Unit

            else -> {
                showMessage(getString(R.string.permission_denied_forever_message))
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_sdk, menu)
        val item = menu.findItem(R.id.action_search)
        bindSearchBack(item) {
            adapter.filter.filter("")
        }
        val sv = item.actionView as? SearchView
        sv?.queryHint = getString(R.string.sdk_search_hint)
        sv?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean = false

            override fun onQueryTextChange(newText: String?): Boolean {
                adapter.filter.filter(newText.orEmpty())
                return true
            }
        })
        return true
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
        disposables.clear()
        adapter.close()
        super.onDestroy()
    }

    @SuppressLint("SetTextI18n")
    private fun loadSdkItems() {
        if (sdkItemsLoading || sdkItemsLoadStarted) return
        sdkItemsLoading = true
        sdkItemsLoadStarted = true
        hideListView()
        disposables.add(
            SdkScanner(applicationContext).scan()
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ state ->
                    state.items?.let { adapter.updateData(it) }
                    progressBar.max = state.total
                    progressBar.progress = state.processed
                    textView.text = state.processed.toString() + "/" + state.total
                    if (state.complete || !state.items.isNullOrEmpty()) showListView()
                    if (state.complete) sdkItemsLoading = false
                }, { error ->
                    sdkItemsLoading = false
                    sdkItemsLoadStarted = false
                    Toast.makeText(this, getString(R.string.data_load_failed, error.message.orEmpty()), Toast.LENGTH_SHORT).show()
                    showListView()
                })
        )
    }

    private fun showListView() {
        progressBar.visibility = View.GONE
        textView.visibility = View.GONE
        listView.visibility = View.VISIBLE
    }

    private fun showMessage(message: String) {
        progressBar.visibility = View.GONE
        listView.visibility = View.GONE
        textView.text = message
        textView.visibility = View.VISIBLE
    }

    private fun hideListView() {
        progressBar.visibility = View.VISIBLE
        textView.visibility = View.VISIBLE
        listView.visibility = View.GONE
    }

    override fun onServiceStateChanged(service: XposedService?) {
        super.onServiceStateChanged(service)
        adapter.refreshScopeState()
    }
}
