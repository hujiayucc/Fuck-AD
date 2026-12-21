package com.hujiayucc.hook.application

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.LocaleList
import com.hujiayucc.hook.author.InstallationSignature
import com.hujiayucc.hook.author.access.AccessHost
import com.hujiayucc.hook.author.access.AccessStores
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.autoskip.AutoSkipAccessibilityService
import com.hujiayucc.hook.autoskip.AutoSkipDaemonManager
import com.hujiayucc.hook.autoskip.AutoSkipRuleStorage
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.ui.activity.MainActivity
import com.hujiayucc.hook.data.Data
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class XYApplication : Application(), XposedServiceHelper.OnServiceListener, AccessHost {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        InstallationSignature.enforce(this)
    }

    override val accountActivity get() = MainActivity::class.java

    override fun accessStores() = AccessStores(prefsBridge, Data.legacyLocal(this))

    internal val initialGrantPublished = java.util.concurrent.CountDownLatch(1)

    override fun onLeaseUpdated() {
        try {
            val manager = AutoSkipDaemonManager
            if (!manager.currentPolicy(this)) {
                manager.invalidateGrant(this)
                val ok = runCatching {
                    contentResolver.call(com.hujiayucc.hook.autoskip.FeatureHub.bridge,
                        "syncPolicy", null, null)?.getBoolean("published") == true
                }.getOrDefault(false)
                if (!ok || !manager.currentPolicy(this)) return
            }
            manager.publishGrant(this)
        } finally {
            initialGrantPublished.countDown()
        }
    }

    override fun onRemoteAccessChanged() {
        AutoSkipAccessibilityService.onAccessChanged(this)
    }

    companion object {
        @Volatile
        var mService: XposedService? = null
            private set
        private val serviceStateListeners = CopyOnWriteArraySet<ServiceStateListener>()

        private fun dispatchServiceState(listener: ServiceStateListener, service: XposedService?) {
            if (serviceStateListeners.contains(listener)) {
                listener.onServiceStateChanged(service)
            }
        }

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean) {
            serviceStateListeners.add(listener)
            if (notifyImmediately) {
                dispatchServiceState(listener, mService)
            }
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            serviceStateListeners.remove(listener)
        }
    }

    override fun onCreate() {
        super.onCreate()
        com.hujiayucc.hook.ui.dashboard.DashboardSettings.applyTheme(this)
        XposedServiceHelper.registerListener(this)
        handleAppLocales()
        DeviceAccess.initialize(this)
        if (android.app.Application.getProcessName() == "$packageName:autoskip") {
            com.hujiayucc.hook.autoskip.AutoSkipKeepAliveCoordinator.sync(this)
        }
        if (android.app.Application.getProcessName() == packageName) {
            com.hujiayucc.hook.autoskip.DailySkipWorker.schedule(this)
        }
    }

    private fun handleAppLocales() {
        AppCompatDelegate.getApplicationLocales().apply {
            if (isEmpty) {
                val systemLocale = LocaleList.getDefault()[0]
                AppCompatDelegate.setApplicationLocales(
                    LocaleListCompat.forLanguageTags(systemLocale.toLanguageTag())
                )
            }
        }
    }

    private fun notifyServiceStateChanged(service: XposedService?) {
        for (listener in serviceStateListeners) {
            dispatchServiceState(listener, service)
        }
    }

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onServiceBind(service: XposedService) {
        main.post {
            if (mService !== service) Data.invalidateRemote()
            mService = service
            DeviceAccess.bindStore()
            AutoSkipRuleStorage.onPreferencesChanged()
            notifyServiceStateChanged(service)
        }
    }

    override fun onServiceDied(service: XposedService) {
        main.post {
            if (mService !== service) return@post
            mService = null
            Data.invalidateRemote()
            DeviceAccess.bindStore()
            AutoSkipRuleStorage.onPreferencesChanged()
            notifyServiceStateChanged(null)
        }
    }
}
