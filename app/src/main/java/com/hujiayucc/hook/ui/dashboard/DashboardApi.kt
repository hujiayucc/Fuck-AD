package com.hujiayucc.hook.ui.dashboard

import android.app.Application
import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Process
import androidx.core.content.edit
import androidx.core.net.toUri
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.application.XYApplication
import com.hujiayucc.hook.author.Auth
import com.hujiayucc.hook.autoskip.CallProvider
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.data.SdkHookerConfig
import com.hujiayucc.hook.autoskip.sha256
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

private fun sessionProviderUri(context: Context) = "content://${context.packageName}.session".toUri()

internal class DashboardHttpException(val status: Int, val body: JSONObject) : IOException("HTTP $status")

internal interface DashboardClient {
    val token: String?
    fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        authenticated: Boolean = true,
        headers: Map<String, String> = emptyMap()
    ): JSONObject
}

internal class DashboardApi(context: Context, private val expectedToken: String? = null) : DashboardClient {
    private val app = context.applicationContext

    @Volatile private var rejectedToken: String? = null

    private val sessionUri = sessionProviderUri(app)

    private fun storedToken(): String? = runCatching {
        val token = if (Application.getProcessName() == app.applicationInfo.processName) {
            app.prefsBridge.getString("token", null)
        } else {
            app.contentResolver.call(sessionUri, "session", null, null)?.getString("token")
        }
        token?.takeIf(String::isNotBlank)
    }.getOrNull()

    override val token: String?
        get() = storedToken()?.takeUnless { it == rejectedToken }

    fun rejectedCurrentToken(): Boolean {
        val rejected = rejectedToken ?: return false
        return storedToken() == rejected
    }

    override fun request(
        method: String,
        path: String,
        body: JSONObject?,
        authenticated: Boolean,
        headers: Map<String, String>
    ): JSONObject {
        require(path.startsWith("/v5/") && !path.contains('\r') && !path.contains('\n'))
        val credential = if (authenticated) token ?: throw DashboardHttpException(401, JSONObject()) else null
        if (authenticated && expectedToken != null && credential != expectedToken) {
            throw DashboardHttpException(401, JSONObject())
        }
        val connection = (URL(Auth.BASEURL + path).openConnection() as HttpsURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = method
            setRequestProperty("Accept", "application/json")
            headers.forEach { (name, value) -> setRequestProperty(name, value) }
            if (credential != null) setRequestProperty("Authorization", "Bearer $credential")
        }
        try {
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_JSON_BYTES)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.use { input ->
                if (connection.contentLengthLong > MAX_JSON_BYTES) throw IOException("Response too large")
                input.readLimited(MAX_JSON_BYTES)
            }.orEmpty()
            val data = runCatching { if (payload.isBlank()) JSONObject() else JSONObject(payload) }
                .getOrElse { if (status in 200..299) throw IOException("Invalid response", it) else JSONObject() }
            if (authenticated && credential != token) throw DashboardHttpException(401, JSONObject())
            if (status == 401 && credential != null) rejectedToken = credential
            if (status !in 200..299) throw DashboardHttpException(status, data)
            return data
        } finally {
            connection.disconnect()
        }
    }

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

    private fun InputStream.readLimited(limit: Int): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val length = read(buffer)
            if (length < 0) break
            if (length > limit - output.size()) throw IOException("Response too large")
            output.write(buffer, 0, length)
            if (Thread.currentThread().isInterrupted) throw IOException("Canceled")
        }
        return output.toString(Charsets.UTF_8.name())
    }

    companion object {
        private const val MAX_JSON_BYTES = 8 * 1024 * 1024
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
            "session" -> Bundle().apply { putString("token", app.prefsBridge.getString("token", null)) }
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
                    val before = JSONObject(current).toString()
                    check(extras?.getString(EXPECTED) == sha256(before)) { "SDK settings changed" }
                    if (arg != before) check(prefs.edit().putString(SdkHookerConfig.PREF_KEY, arg).commit())
                    Bundle.EMPTY
                }
            }
            else -> throw IllegalArgumentException("Unknown operation")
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
