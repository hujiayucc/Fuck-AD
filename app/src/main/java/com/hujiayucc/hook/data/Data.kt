package com.hujiayucc.hook.data

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.hujiayucc.hook.application.XYApplication
import io.github.libxposed.service.XposedService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Data {
    private const val PREFS_NAME = "config"
    private const val SKIP_PREFS = "auto_skip_settings_v1"
    private const val IMPORTED = "settingsImported"
    internal const val LEGACY_HITS = "autoSkipHitLogs"
    private val prefsLock = Any()
    private data class RemoteStore(val service: XposedService, val prefs: SharedPreferences)
    @Volatile private var remote: RemoteStore? = null
    @Volatile private var cachedLocalPrefs: SharedPreferences? = null

    fun invalidateRemote() {
        synchronized(prefsLock) { remote = null }
    }

    val Context.prefsBridge: SharedPreferences
        get() {
            // Never write the main process's local credentials file from the skip process.
            if (Application.getProcessName() == packageName + ":autoskip") return skipPreferences(this)
            val service = XYApplication.mService ?: return localPrefs()
            remote?.takeIf { it.service === service }?.let { return it.prefs }
            return synchronized(prefsLock) {
                val current = XYApplication.mService ?: return@synchronized localPrefs()
                remote?.takeIf { it.service === current }?.prefs
                    ?: runCatching { current.getRemotePreferences(PREFS_NAME) }
                        .getOrNull()?.also { remote = RemoteStore(current, it) }
                    ?: localPrefs()
            }
        }

    internal fun legacyLocal(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Only :autoskip opens this store. Old local rules stay available through a one-time copy. */
    internal fun skipPreferences(context: Context): SharedPreferences {
        val target = context.applicationContext.getSharedPreferences(SKIP_PREFS, Context.MODE_PRIVATE)
        if (target.getBoolean(IMPORTED, false)) return target
        synchronized(prefsLock) {
            if (target.getBoolean(IMPORTED, false)) return target
            val editor = target.edit()
            for ((name, value) in legacyLocal(context).all) {
                if (!name.startsWith("autoSkip") || name == LEGACY_HITS) continue
                when (value) {
                    is String -> editor.putString(name, value)
                    is Boolean -> editor.putBoolean(name, value)
                    is Long -> editor.putLong(name, value)
                    is Int -> editor.putInt(name, value)
                    is Float -> editor.putFloat(name, value)
                    is Set<*> -> editor.putStringSet(name, value.filterIsInstance<String>().toSet())
                }
            }
            check(editor.putBoolean(IMPORTED, true).commit())
        }
        return target
    }

    private fun Context.localPrefs(): SharedPreferences {
        cachedLocalPrefs?.let { return it }
        return synchronized(prefsLock) {
            cachedLocalPrefs ?: legacyLocal(this).also {
                cachedLocalPrefs = it
            }
        }
    }

    fun String.formatTime(pattern: String = "yyyy-MM-dd"): Date {
        val forMat = SimpleDateFormat(pattern, Locale.US)
        return forMat.parse(this)!!
    }
}
