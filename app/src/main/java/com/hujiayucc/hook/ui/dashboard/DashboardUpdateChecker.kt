package com.hujiayucc.hook.ui.dashboard

import android.app.Application
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.hujiayucc.hook.BuildConfig
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.SerialDisposable
import io.reactivex.rxjava3.schedulers.Schedulers

internal data class UpdateVersion(val name: String, val code: Long)

/** Main-thread coordinator. Only the public release lookup runs on the IO scheduler. */
internal class DashboardUpdateChecker @JvmOverloads constructor(
    app: Application,
    private val latest: (String) -> DashboardRelease? = DashboardUpdates(app, DashboardApi(app))::latest,
    private val now: () -> Long = System::currentTimeMillis,
    private val installed: Int = BuildConfig.VERSION_CODE
) : AndroidViewModel(app) {
    enum class Phase { UNKNOWN, CHECKING, UP_TO_DATE, AVAILABLE, FAILED }
    data class State(val phase: Phase, val available: UpdateVersion?, val expiresAt: Long)

    private val prefs = DashboardSettings.preferences(app)
    private var channel = DashboardSettings.channel(app)
    private val requests = mutableMapOf<String, SerialDisposable>()
    private var manual = false
    private var feedback: Result<DashboardRelease?>? = null
    private val current = MutableLiveData(readCache(channel, now()).state())
    val state: LiveData<State> get() = current

    fun checkIfNeeded() = check(false)
    fun checkNow() = check(true)

    fun onChannelChanged() {
        val selected = DashboardSettings.channel(getApplication())
        if (selected == channel) return
        channel = selected
        manual = false
        feedback = null
        checkIfNeeded()
    }

    // Consume a manual result only once, including across Activity recreation.
    fun takeFeedback(): Result<DashboardRelease?>? = feedback.also { feedback = null }

    private fun check(force: Boolean) {
        val key = channel
        val time = now()
        val cache = readCache(key, time)
        if (force) manual = true
        if (key in requests) {
            current.value = cache.state(Phase.CHECKING)
            return
        }
        if (!force && !cache.due(time)) {
            current.value = cache.state()
            return
        }
        val request = SerialDisposable()
        requests[key] = request
        current.value = cache.state(Phase.CHECKING)
        request.set(Single.fromCallable { Result.success(latest(key)) }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ finish(key, it) }, { finish(key, Result.failure(it)) }))
    }

    private fun finish(key: String, result: Result<DashboardRelease?>) {
        requests.remove(key)
        val time = now()
        val cache = result.fold(
            onSuccess = { release ->
                Cache(time, time, release?.let { UpdateVersion(it.versionName, it.versionCode) })
            },
            onFailure = { readCache(key, time).copy(attempt = time) }
        )
        // Save only the display summary. Downloads always use a fresh, validated release.
        val prefix = "release_${key}_"
        prefs.edit {
            putInt(prefix + "local_version_code", installed)
            putLong(prefix + "last_success_at", cache.success)
            putLong(prefix + "last_attempt_at", cache.attempt)
            putLong(prefix + "latest_version_code", cache.available?.code ?: 0L)
            putString(prefix + "latest_version_name", cache.available?.name)
        }
        if (key != channel) return
        if (manual) feedback = result
        manual = false
        current.value = if (result.isFailure) cache.state(Phase.FAILED) else cache.state()
    }

    private data class Cache(
        val success: Long = 0L, val attempt: Long = 0L, val available: UpdateVersion? = null
    ) {
        fun due(time: Long) = when {
            attempt > success -> time - attempt >= RETRY_MS
            success == 0L -> true
            else -> time - success >= FRESH_MS
        }

        fun state(phase: Phase? = null) = State(phase ?: when {
            attempt > success -> Phase.FAILED
            available != null -> Phase.AVAILABLE
            success > 0L -> Phase.UP_TO_DATE
            else -> Phase.UNKNOWN
        }, available, success + MAX_AGE_MS)
    }

    private fun readCache(key: String, time: Long): Cache {
        val prefix = "release_${key}_"
        try {
            if (prefs.getInt(prefix + "local_version_code", -1) != installed) return Cache()
            val success = prefs.getLong(prefix + "last_success_at", 0L)
            val attempt = prefs.getLong(prefix + "last_attempt_at", 0L)
            if (success !in 0L..attempt || attempt > time) return Cache()
            if (success == 0L || time - success >= MAX_AGE_MS) {
                return Cache(attempt = if (attempt > success) attempt else 0L)
            }
            val code = prefs.getLong(prefix + "latest_version_code", 0L)
            if (code == 0L) return Cache(success, attempt)
            val name = prefs.getString(prefix + "latest_version_name", null)
            if (code <= installed || name.isNullOrBlank() || name.length > 160) return Cache()
            return Cache(success, attempt, UpdateVersion(name, code))
        } catch (_: ClassCastException) {
            return Cache()
        }
    }

    override fun onCleared() {
        requests.values.forEach { it.dispose() }
        requests.clear()
    }

    private companion object {
        const val RETRY_MS = 15 * 60_000L
        const val FRESH_MS = 6 * 60 * 60_000L
        const val MAX_AGE_MS = 24 * 60 * 60_000L
    }
}
