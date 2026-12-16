package com.hujiayucc.hook.application

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.LocaleList
import com.hujiayucc.hook.autoskip.AutoSkipRuleStorage
import com.hujiayucc.hook.data.Data
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class XYApplication: Application(), XposedServiceHelper.OnServiceListener {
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
            AutoSkipRuleStorage.onPreferencesChanged()
            notifyServiceStateChanged(service)
        }
    }

    override fun onServiceDied(service: XposedService) {
        main.post {
            if (mService !== service) return@post
            mService = null
            Data.invalidateRemote()
            AutoSkipRuleStorage.onPreferencesChanged()
            notifyServiceStateChanged(null)
        }
    }
}
