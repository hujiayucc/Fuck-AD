package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Process
import androidx.core.content.edit
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.application.XYApplication
import com.hujiayucc.hook.author.access.AuthorizedApi
import com.hujiayucc.hook.author.access.AuthorizationHttpException
import com.hujiayucc.hook.author.access.AuthorizedClient
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.author.access.SessionBridge
import com.hujiayucc.hook.author.access.sessionProviderUri
import com.hujiayucc.hook.autoskip.CallProvider
import com.hujiayucc.hook.autoskip.sha256
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.data.SdkHookerConfig
import org.json.JSONObject

internal typealias DashboardClient = AuthorizedClient
internal typealias DashboardHttpException = AuthorizationHttpException

internal class DashboardApi(context: Context, expectedToken: String? = null) :
    DashboardClient by AuthorizedApi(context, expectedToken) {
    private val app = context.applicationContext

    fun supported(): Boolean = try {
        request("GET", "/v5/capabilities", authenticated = false).optInt("version") >= 5
    } catch (e: DashboardHttpException) {
        if (e.status in setOf(404, 405, 501)) false else throw e
    }

    fun reportVersionIfAllowed() = synchronized(telemetryLock) {
        val prefs = DashboardSettings.preferences(app)
        if (!prefs.getBoolean("telemetry_enabled", false)) return@synchronized
        val day = Math.floorDiv(System.currentTimeMillis(), 86_400_000L)
        val key = "telemetry_version_${BuildConfig.VERSION_CODE}"
        if (prefs.getLong(key, Long.MIN_VALUE) >= day) return@synchronized
        request("POST", "/v5/telemetry", JSONObject().put("versionCode", BuildConfig.VERSION_CODE), authenticated = false)
        prefs.edit { putLong(key, day) }
    }

    companion object {
        private val telemetryLock = Any()
    }
}

/** Same-UID access to the main process. Scope queries never read or return account data. */
class SessionProvider : CallProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == Process.myUid())
        if (method == IN_SCOPE) {
            val allowed = !arg.isNullOrBlank() && extras == null && runCatching {
                XYApplication.mService?.scope?.contains(arg) == true
            }.getOrDefault(false)
            return Bundle().apply { putBoolean(ALLOWED, allowed) }
        }
        val app = requireNotNull(context).applicationContext
        return when (method) {
            LEGACY_CLEAR -> {
                check(Data.legacyLocal(app).edit().remove(Data.LEGACY_HITS).commit())
                Bundle.EMPTY
            }
            SDK_CONFIG -> synchronized(SdkHookerConfig) {
                // Use the same store and lock as the SDK settings screen, even when Xposed is bound.
                val prefs = app.prefsBridge
                val current = prefs.getString(SdkHookerConfig.PREF_KEY, null).orEmpty().ifBlank { "{}" }
                if (arg == null) {
                    Bundle().apply { putString(SDK_CONFIG, current) }
                } else {
                    check(DeviceAccess.allowed)
                    val before = JSONObject(current).toString()
                    check(extras?.getString(EXPECTED) == sha256(before)) { "SDK settings changed" }
                    if (arg != before) check(prefs.edit().putString(SdkHookerConfig.PREF_KEY, arg).commit())
                    Bundle.EMPTY
                }
            }
            else -> SessionBridge.handleCall(app, method, arg, extras)
        }
    }

    companion object {
        private const val IN_SCOPE = "inScope"

        private const val ALLOWED = "allowed"
        private const val LEGACY_CLEAR = "clearLegacyHits"
        private const val SDK_CONFIG = "sdkConfig"
        private const val EXPECTED = "expected"

        internal fun clearLegacyHits(context: Context) {
            checkNotNull(context.contentResolver.call(sessionProviderUri(context), LEGACY_CLEAR, null, null))
        }

        internal fun sdkConfig(context: Context): JSONObject {
            val result = context.contentResolver.call(sessionProviderUri(context), SDK_CONFIG, null, null)
            return JSONObject(checkNotNull(result?.getString(SDK_CONFIG)))
        }

        internal fun replaceSdkConfig(context: Context, expected: JSONObject, replacement: JSONObject) {
            val extras = Bundle().apply { putString(EXPECTED, sha256(expected.toString())) }
            checkNotNull(context.contentResolver.call(sessionProviderUri(context), SDK_CONFIG, replacement.toString(), extras))
        }

        internal fun inScope(context: Context, pkg: String): Boolean {
            return context.contentResolver.call(sessionProviderUri(context), IN_SCOPE, pkg, null)
                ?.getBoolean(ALLOWED) == true
        }
    }
}
