package com.hujiayucc.hook

import com.hujiayucc.hook.author.access.ModuleAccess
import android.content.SharedPreferences
import android.util.Log
import com.hujiayucc.hook.data.FallbackSharedPreferences
import com.hujiayucc.hook.hooker.sdk.SdkHookerRegistry
import com.hujiayucc.hook.hooker.app.HookerRegistry
import com.hujiayucc.hook.hooker.sdk.SdkHookerResolver
import com.hujiayucc.hook.hooker.util.ClickInfo
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class ModuleMain : XposedModule() {
    companion object {
        private const val TAG = "ModuleMain"
        private const val PREFS_NAME = "config"

        @Volatile
        private var dexKitLoadResult: Boolean? = null

        var prefs: SharedPreferences = FallbackSharedPreferences
            private set
        lateinit var module: XposedModule
            private set

        fun ensureDexKitLoaded(): Boolean {
            dexKitLoadResult?.let { return it }

            return synchronized(this) {
                dexKitLoadResult ?: runCatching {
                    System.loadLibrary("dexkit")
                }.isSuccess.also { dexKitLoadResult = it }
            }
        }
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        module = this
        val remotePreferences = runCatching {
            getRemotePreferences(PREFS_NAME)
        }.onFailure { error ->
            runCatching {
                log(Log.WARN, TAG, "Remote preferences unavailable; using fallback preferences", error)
            }
        }
        prefs = remotePreferences.getOrDefault(FallbackSharedPreferences)
        ModuleAccess.bind(prefs.takeUnless { it === FallbackSharedPreferences })
        log(
            Log.INFO,
            TAG,
            "Module loaded: process=${param.processName}, framework=$frameworkName, " +
                "api=$apiVersion, remotePreferences=${remotePreferences.isSuccess}",
            null
        )
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        try {
            if (prefs === FallbackSharedPreferences) {
                prefs = runCatching { getRemotePreferences(PREFS_NAME) }.getOrDefault(FallbackSharedPreferences)
                ModuleAccess.bind(prefs.takeUnless { it === FallbackSharedPreferences })
            }
            if (!ModuleAccess.isAuthorized()) {
                logIfDebug("Skip hooks: ${param.packageName}")
                return
            }
            val appHookers = HookerRegistry.create(param.packageName)
            logIfDebug(
                "Package ready: package=${param.packageName}, appHookers=" +
                    appHookers.joinToString { it.javaClass.simpleName }.ifEmpty { "none" }
            )
            val hookers = listOfNotNull(ClickInfo.takeIf { it.isEnabled() }) + appHookers
            hookers.forEach { it.call(param) }
            if (appHookers.isEmpty()) {
                resolveSdkHookerTargets(param.packageName, param.classLoader).forEach { match ->
                    SdkHookerRegistry.install(match.target, param)
                }
            }
        } catch (error: LinkageError) {
            log(Log.ERROR, TAG, "onPackageReady linkage error: ${param.packageName}", error)
        } catch (error: Exception) {
            logIfDebug("onPackageReady", error)
        }
    }

    private fun resolveSdkHookerTargets(
        packageName: String,
        classLoader: ClassLoader
    ) = SdkHookerResolver.resolve(packageName, classLoader).also { targets ->
        logIfDebug("SDK fallback resolved: $packageName -> ${SdkHookerResolver.describe(targets)}")
    }

    private fun logIfDebug(message: String) {
        if (isDebugLoggingEnabled()) log(Log.DEBUG, TAG, message, null)
    }

    private fun logIfDebug(stage: String, error: Throwable) {
        if (isDebugLoggingEnabled()) log(Log.ERROR, TAG, "$stage error", error)
    }

    private fun isDebugLoggingEnabled(): Boolean {
        return runCatching { prefs.getBoolean("errorLog", false) }.getOrDefault(false)
    }
}
