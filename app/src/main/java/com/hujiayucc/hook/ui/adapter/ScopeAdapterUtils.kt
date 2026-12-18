package com.hujiayucc.hook.ui.adapter

import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.DeviceAccess

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import com.google.android.material.materialswitch.MaterialSwitch
import com.hujiayucc.hook.R
import com.hujiayucc.hook.application.XYApplication
import io.github.libxposed.service.XposedService
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import java.lang.ref.WeakReference
import java.text.Collator
import java.util.Locale

/** Adapter-owned snapshot. The framework is queried on refresh, never while binding rows. */
internal class ScopeAdapterUtils(private val listChanged: () -> Unit) {
    private var service: XposedService? = null
    private var read: Disposable? = null
    private var packages: Set<String> = emptySet()
    private val pending = mutableSetOf<String>()
    private var ready = false
    private var closed = false

    fun refresh() {
        if (closed) return
        val current = XYApplication.mService
        read?.dispose()
        if (service !== current) {
            service = current
            pending.clear()
            packages = emptySet()
            ready = false
            listChanged()
        }
        if (current == null) return
        read = Single.fromCallable { current.scope.filterNotNull().toSet() }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ snapshot ->
                if (current !== service || closed) return@subscribe
                packages = snapshot
                ready = true
                listChanged()
            }, {
                ready = false
                listChanged()
            })
    }

    fun close() {
        closed = true
        read?.dispose()
        pending.clear()
        service = null
    }

    fun <T> sortByScope(items: List<T>, packageNameOf: (T) -> String, appNameOf: (T) -> String): List<T> {
        val collator = Collator.getInstance(Locale.CHINA)
        return items.sortedWith { a, b ->
            val scopeOrder = compareValues(packageNameOf(a) !in packages, packageNameOf(b) !in packages)
            if (scopeOrder != 0) scopeOrder else collator.compare(appNameOf(a), appNameOf(b))
        }
    }

    fun bindScopeSwitch(context: Context, button: MaterialSwitch, packageName: String) {
        button.visibility = View.VISIBLE
        button.isEnabled = packageName !in pending
        button.isChecked = packageName in packages
        AccessUi.mark(button, !DeviceAccess.allowed && !button.isChecked)
        button.setOnClickListener {
            val requested = button.isChecked
            button.isChecked = packageName in packages
            if (requested && !AccessUi.require(context)) return@setOnClickListener
            val current = service
            if (!ready || closed || current == null || current !== XYApplication.mService) {
                Toast.makeText(context, R.string.scope_service_unavailable, Toast.LENGTH_SHORT).show()
                refresh()
                return@setOnClickListener
            }
            if (!pending.add(packageName)) return@setOnClickListener
            button.isEnabled = false
            val response = ScopeResponse(this, context.applicationContext, current, packageName)
            try {
                if (requested) {
                    current.requestScope(listOf(packageName), response)
                } else {
                    current.removeScope(listOf(packageName))
                    response.removed()
                }
            } catch (_: Exception) {
                response.onScopeRequestFailed(context.getString(R.string.scope_service_unavailable))
            }
        }
    }

    private fun complete(current: XposedService, pkg: String, change: (Set<String>) -> Set<String>): Boolean {
        if (closed || service !== current || current !== XYApplication.mService || !pending.remove(pkg)) return false
        // An older read must not overwrite a newer callback.
        read?.dispose()
        packages = change(packages)
        listChanged()
        return true
    }

    /** No references to a recycled switch or to its Activity outlive a pending request. */
    private class ScopeResponse(
        owner: ScopeAdapterUtils,
        private val app: Context,
        private val service: XposedService,
        private val pkg: String
    ) : XposedService.OnScopeEventListener {
        private val owner = WeakReference(owner)

        fun removed() {
            owner.get()?.complete(service, pkg) { it - pkg }
        }

        override fun onScopeRequestApproved(approved: List<String?>) {
            val additions = approved.filterNotNull().toSet()
            main.post { owner.get()?.complete(service, pkg) { it + additions } }
        }

        override fun onScopeRequestFailed(message: String) {
            main.post {
                if (owner.get()?.complete(service, pkg) { it } == true) {
                    Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
                }
            }
        }

        companion object {
            private val main = Handler(Looper.getMainLooper())
        }
    }
}
