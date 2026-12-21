package com.hujiayucc.hook.ui.dashboard

import android.app.Application
import android.os.Looper
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.author.BuildConfig as AuthorBuildConfig
import com.hujiayucc.hook.ui.dashboard.DashboardUpdateChecker.Phase
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.TestScheduler
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DashboardUpdateCheckerHostTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val io = TestScheduler()
    private val calls = mutableListOf<String>()
    private var time = 1_800_000_000_000L
    private val next = DashboardRelease(BuildConfig.VERSION_CODE + 1L, "next",
        URL("https://example.org/test.apk"), "a".repeat(64), AuthorBuildConfig.OFFICIAL_CERT_SHA256, "notes")
    private var response: (String) -> DashboardRelease? = { next }

    @Before fun start() {
        DashboardSettings.preferences(app).edit().clear().commit()
        RxJavaPlugins.setIoSchedulerHandler { io }
    }

    @After fun stop() {
        RxJavaPlugins.setIoSchedulerHandler(null)
    }

    private fun checker(installed: Int = BuildConfig.VERSION_CODE) = DashboardUpdateChecker(
        app, { calls.add(it); response(it) }, { time }, installed)

    private fun finish() {
        io.triggerActions()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun anonymousAutomaticChecksAreSilentAndCachedAcrossLaunches() {
        val first = checker()
        assertEquals(Phase.UNKNOWN, first.state.value!!.phase)
        first.checkIfNeeded()
        first.checkIfNeeded()
        assertEquals(Phase.CHECKING, first.state.value!!.phase)
        finish()
        assertEquals(Phase.AVAILABLE, first.state.value!!.phase)
        assertNull(first.takeFeedback())
        time += 6 * HOUR - 1
        val restored = checker()
        assertEquals(next.versionCode, restored.state.value!!.available?.code)
        restored.checkIfNeeded()
        finish()
        assertEquals(listOf("stable"), calls)
        time++
        response = { null }
        restored.checkIfNeeded()
        finish()
        assertEquals(2, calls.size)
        assertEquals(Phase.UP_TO_DATE, restored.state.value!!.phase)
        assertNull(checker().state.value!!.available)
        checker().checkIfNeeded()
        finish()
        assertEquals(2, calls.size)
    }

    @Test fun manualCheckJoinsInflightCheckAndIgnoresSuccessfulCache() {
        val subject = checker()
        subject.checkIfNeeded()
        repeat(3) { subject.checkNow() }
        finish()
        assertEquals(1, calls.size)
        assertEquals(next, subject.takeFeedback()!!.getOrThrow())
        assertNull(subject.takeFeedback())
        assertNotNull(subject.state.value!!.available)
        response = { null }
        subject.checkNow()
        finish()
        assertEquals(2, calls.size)
        assertNull(subject.takeFeedback()!!.getOrThrow())
        assertNull(subject.state.value!!.available)
    }

    @Test fun previousChannelCannotShowDialogOrReplaceSelectedResult() {
        val subject = checker()
        response = { if (it == "stable") next else null }
        subject.checkNow()
        DashboardSettings.updateChannel(app, "beta")
        subject.onChannelChanged()
        val seen = mutableListOf<UpdateVersion>()
        subject.state.observeForever { it.available?.let(seen::add) }
        finish()
        assertTrue(seen.isEmpty())
        assertNull(subject.takeFeedback())
        assertEquals(Phase.UP_TO_DATE, subject.state.value!!.phase)
        DashboardSettings.updateChannel(app, "stable")
        subject.onChannelChanged()
        assertNotNull(subject.state.value!!.available)
        DashboardSettings.updateChannel(app, "beta")
        subject.onChannelChanged()
        assertNull(subject.state.value!!.available)
        finish()
        assertEquals(listOf("stable", "beta"), calls)
    }

    @Test fun failedCheckHasCooldownButCannotKeepStaleDotAlive() {
        val subject = checker()
        subject.checkIfNeeded()
        finish()
        response = { throw IOException("offline") }
        time += 6 * HOUR
        subject.checkIfNeeded()
        finish()
        assertEquals(Phase.FAILED, subject.state.value!!.phase)
        assertNotNull(subject.state.value!!.available)
        assertNull(subject.takeFeedback())
        time += HOUR / 4 - 1
        checker().checkIfNeeded()
        finish()
        assertEquals(2, calls.size)
        time++
        subject.checkIfNeeded()
        finish()
        assertEquals(3, calls.size)
        subject.checkNow()
        finish()
        assertTrue(subject.takeFeedback()!!.isFailure)
        time += 18 * HOUR - HOUR / 4
        subject.checkIfNeeded()
        assertNull(subject.state.value!!.available)
        finish()
        assertNull(checker().state.value!!.available)
    }

    @Test fun installClockRollbackAndMalformedCacheInvalidateOldState() {
        checker().checkIfNeeded()
        finish()
        val installed = checker(next.versionCode.toInt())
        assertNull(installed.state.value!!.available)
        time--
        assertNull(checker().state.value!!.available)
        time++
        DashboardSettings.preferences(app).edit().putString("release_stable_latest_version_code", "bad").commit()
        assertNull(checker().state.value!!.available)
        response = { null }
        installed.checkIfNeeded()
        finish()
        assertEquals(2, calls.size)
        assertEquals(Phase.UP_TO_DATE, installed.state.value!!.phase)
    }

    @Test fun realManifestValidationRejectsWrongChannelCertificateAndMalformedReleases() {
        val updates = DashboardUpdates(app, DashboardApi(app))
        val manifest = JSONObject().put("versionCode", next.versionCode)
            .put("versionName", next.versionName).put("channel", "beta")
            .put("url", next.url.toString()).put("sha256", next.sha256)
            .put("certificateSha256", next.certificateSha256)
        response = { updates.validatedRelease(manifest, it) }
        val subject = checker()
        subject.checkIfNeeded()
        finish()
        assertEquals(Phase.FAILED, subject.state.value!!.phase)
        assertNull(subject.state.value!!.available)
        assertEquals(next.versionCode, updates.validatedRelease(manifest, "beta")?.versionCode)
        for ((key, value) in listOf("url" to "http://example.org/test.apk", "sha256" to "bad",
            "certificateSha256" to "0".repeat(64), "versionName" to "")) {
            assertThrows(UpdateProblem::class.java) {
                updates.validatedRelease(JSONObject(manifest.toString()).put(key, value), "beta")
            }
        }
        for (code in listOf(BuildConfig.VERSION_CODE, BuildConfig.VERSION_CODE - 1)) {
            assertNull(updates.validatedRelease(manifest.put("versionCode", code), "beta"))
        }
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
