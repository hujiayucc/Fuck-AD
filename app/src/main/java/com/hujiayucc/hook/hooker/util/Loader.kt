package com.hujiayucc.hook.hooker.util

import android.content.SharedPreferences
import android.os.SystemClock
import com.hujiayucc.hook.author.JwtUtils
import com.hujiayucc.hook.author.JwtUtils.authorization
import com.hujiayucc.hook.data.FallbackSharedPreferences

/** Process-local authorization. No host Activity, dialog, network call or process termination. */
internal object Loader {
    private val lock = Any()
    @Volatile private var source: SharedPreferences = FallbackSharedPreferences
    private val authorization = AuthorizationCache(
        now = { SystemClock.elapsedRealtime() / 1000L },
        verify = {
            val prefs = source
            if (prefs === FallbackSharedPreferences) JwtUtils.Authorization(JwtUtils.Status.UNAVAILABLE)
            else prefs.authorization()
        }
    )

    // Remote preferences keep weak listener references.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == null || key in JwtUtils.credentialKeys) {
            if (prefs === source) authorization.invalidate()
        }
    }

    fun bind(prefs: SharedPreferences) = synchronized(lock) {
        if (source === prefs) return@synchronized
        authorization.invalidate()
        runCatching { source.unregisterOnSharedPreferenceChangeListener(listener) }
        source = FallbackSharedPreferences
        if (prefs !== FallbackSharedPreferences) {
            runCatching {
                prefs.registerOnSharedPreferenceChangeListener(listener)
                source = prefs
            }
        }
        authorization.invalidate()
    }

    fun guarded(action: () -> Unit): () -> Unit = authorization.guarded(action)

    fun status(): JwtUtils.Status = authorization.status()

    fun isAuthorized(): Boolean = status() == JwtUtils.Status.AUTHORIZED
}
