package com.hujiayucc.hook.autoskip

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.provider.Settings
import org.json.JSONObject
import androidx.core.view.allViews
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
import com.hujiayucc.hook.ui.dashboard.captureDashboard
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeepAliveHostTest {
    private lateinit var app: Context
    private val manager = AutoSkipDaemonManager

    @Before fun start() {
        app = RuntimeEnvironment.getApplication()
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        Data.invalidateRemote()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        AccessFixture.sponsor()
    }

    @After fun stop() { AccessFixture.clear() }

    @Test fun bootAndClockBoundaries() {
        val grant = JSONObject("""{"schema":7,"boot":7,"authorized":true,"authorizedAt":1000,"authorizedUntil":1200,"elapsedUntil":250}""")
        fun valid(boot: Int, now: Long, elapsed: Long) = DaemonDiagnostics.validGrant(grant, boot, now, elapsed)
        assertTrue(valid(7, 1000, 50))
        assertFalse(valid(8, 1000, 50))
        assertFalse(valid(7, 999, 50))
        assertFalse(valid(7, 1200, 50))
        assertFalse(valid(7, 1100, 250))
        val status = DaemonStatus("test", 1, 100, "healthy", true, true, 0, 0, 0,
            boot = 7, elapsed = 10, scriptRevision = 1, schemaVersion = 7)
        assertTrue(status.isCurrent(7, 100000))
        assertFalse(status.isCurrent(7, 101000))
        assertFalse(status.isCurrent(8, 11000))
        assertFalse(status.isCurrent(7, 9999))
        assertFalse(status.copy(scriptRevision = 0).isCurrent(7, 11000))
    }

    @Test fun disabledPolicyCannotBeReopenedByRenewalAndPauseIsPublished() {
        assertTrue(AutoSkipSettings.setDaemonKeepAliveEnabled(app, true))
        app.getSharedPreferences("skip_features", 0).edit().putLong("pause", Long.MAX_VALUE).commit()
        assertTrue(manager.writeConfig(app))
        assertEquals(R.string.watch_paused, DaemonDiagnostics.read(app).label)
        assertEquals(120000L, AutoSkipHealth.freshWindow(app))
        assertTrue(AutoSkipSettings.setDaemonKeepAliveEnabled(app, false))
        assertTrue(manager.writeConfig(app))
        val policy = manager.configFile(app).readText()
        assertTrue(manager.publishGrant(app))
        assertEquals(policy, manager.configFile(app).readText())
        assertEquals(R.string.watch_off, DaemonDiagnostics.read(app).label)
        app.featurePrefs().edit().putBoolean("daemonCleanup", true).commit()
        assertTrue(manager.writeConfig(app))
        assertEquals(R.string.watch_cleanup_pending, DaemonDiagnostics.read(app).label)
    }

    @Test fun stopPublishesBeforeRootPromptReturnsAndFailedCleanupCanBeRetriedWithoutLicense() {
        val coordinator = AutoSkipKeepAliveCoordinator
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        coordinator.submit(app, true) {
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(manager.snapshot(manager.configFile(app))!!.getBoolean("requested"))
            AccessFixture.clear()
            coordinator.submit(app, false) { false }
            await { manager.snapshot(manager.configFile(app))?.optBoolean("cleanupPending") == true }
            assertFalse(manager.snapshot(manager.configFile(app))!!.getBoolean("requested"))
        } finally {
            release.countDown()
        }
        await { !coordinator.busy }
        assertEquals(R.string.watch_cleanup_pending, DaemonDiagnostics.read(app).label)
        coordinator.submit(app, false) { true }
        await { !coordinator.busy }
        assertEquals(R.string.watch_off, DaemonDiagnostics.read(app).label)
        assertFalse(AutoSkipSettings.daemonKeepAliveEnabled(app))
    }

    @Test fun generatedScriptAcceptsActualPublicationsAndRejectsStaleOrPausedOnes() {
        val script = requireNotNull(javaClass.getResourceAsStream("/raw/autoskip_watchdog.sh"))
            .bufferedReader().use { it.readText() }
        val entry = "\nwatchdog_main \"\$@\"\n"
        check(script.endsWith(entry))
        val harness = script.removeSuffix(entry) + """
            CONFIG_FILE=autoskip_daemon_config.json
            GRANT_FILE=autoskip_daemon_grant.json
            WATCHDOG_BOOT=$1
            now_sec() { echo ${System.currentTimeMillis() / 1000}; }
            elapsed_seconds() { echo ${android.os.SystemClock.elapsedRealtime() / 1000}; }
            daemon_authorized
        """
        fun accepted(boot: Int = 7): Boolean {
            val process = ProcessBuilder("/bin/sh", "-c", harness, "watchdog-test", boot.toString())
                .directory(app.noBackupFilesDir).start()
            check(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
            return process.exitValue() == 0
        }
        assertTrue(AutoSkipSettings.setDaemonKeepAliveEnabled(app, true))
        AutoSkipSettings.setEnabled(app, true)
        assertTrue(manager.publishGrant(app))
        await { manager.snapshot(manager.configFile(app))?.optBoolean("active") == true }
        assertFalse(accepted())
        assertEquals(120000L, AutoSkipHealth.freshWindow(app))
        app.featurePrefs().edit().putInt("verifiedDaemon", 7).putInt("verifiedRevision", 1).commit()
        assertTrue(manager.writeConfig(app))
        assertEquals(120000L, AutoSkipHealth.freshWindow(app))
        manager.statusFile(app).writeText("""{"schemaVersion":7,"scriptRevision":1,"boot":7,"pid":12,"elapsed":${android.os.SystemClock.elapsedRealtime() / 1000}}""")
        assertEquals(45000L, AutoSkipHealth.freshWindow(app))
        assertTrue(accepted())
        assertFalse(accepted(8))
        app.featurePrefs().edit().putLong("pause", System.currentTimeMillis() + 60_000).commit()
        assertTrue(manager.writeConfig(app))
        assertFalse(accepted())
        app.featurePrefs().edit().remove("pause").commit()
        assertTrue(manager.writeConfig(app))
        assertTrue(accepted())
        AccessFixture.clear()
        assertTrue(manager.publishGrant(app))
        assertFalse(accepted())
    }

    @Test fun firstInstallFailureLeavesNoVerifiedPolicyOrFastHeartbeat() {
        AutoSkipSettings.setEnabled(app, true)
        AutoSkipKeepAliveCoordinator.submit(app, true) {
            assertFalse(manager.snapshot(manager.configFile(app))!!.getBoolean("verified"))
            false
        }
        await { !AutoSkipKeepAliveCoordinator.busy }
        assertFalse(AutoSkipSettings.daemonKeepAliveEnabled(app))
        assertFalse(manager.snapshot(manager.configFile(app))!!.getBoolean("verified"))
        assertEquals(120000L, AutoSkipHealth.freshWindow(app))
        assertEquals(R.string.watch_failed, DaemonDiagnostics.read(app).label)
    }

    @Test fun pendingReviewNeverClearsAnActiveOrReplacedMarker() {
        val marker = manager.pendingFile(app)
        AccessibilitySettingsLease.acquire(app, "simulated")!!.use {
            val token = java.io.File(AccessibilitySettingsLease.lockDirectory(app), "token").readText()
            marker.writeText(token)
            val live = DaemonDiagnostics.read(app)
            assertEquals(R.string.watch_rebind, live.label)
            assertNull(live.marker)
        }
        val orphan = DaemonDiagnostics.read(app)
        assertEquals(R.string.watch_interrupted, orphan.label)
        marker.writeText("next")
        assertFalse(DaemonDiagnostics.acknowledge(app, orphan.marker!!))
        assertEquals("next", marker.readText())
        assertTrue(DaemonDiagnostics.acknowledge(app, "next"))
        assertFalse(marker.exists())
        assertFalse(AutoSkipSettings.daemonKeepAliveEnabled(app))
    }

    @Test fun monotonicHeartbeatSurvivesWallClockChangesAndErrorsCannotReviveIt() {
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val health = AutoSkipHealthState(serviceConnected = true, lastHeartbeatAt = 1234L, heartbeatElapsed = elapsed)
        assertTrue(AutoSkipHealth.hasFreshHeartbeat(AutoSkipHealthState.fromJson(health.toJson()), 1L))
        shadowOf(Looper.getMainLooper()).idleFor(46, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(AutoSkipHealth.hasFreshHeartbeat(health, 1235L, 45000L))
        AutoSkipHealth.markDisconnected(app, "unbind")
        AutoSkipHealth.recordError(app, "notification", Exception("test"), 1)
        await { AutoSkipHealth.read(app)?.lastError?.isNotEmpty() == true }
        assertFalse(AutoSkipHealth.read(app)!!.serviceConnected)
    }

    @Test fun staleReadyFileCannotOverrideDisconnectedLiveService() {
        AutoSkipSettings.setEnabled(app, true)
        assertTrue(AutoSkipSettings.setDaemonKeepAliveEnabled(app, true))
        app.featurePrefs().edit().putInt("verifiedDaemon", 7).putInt("verifiedRevision", 1).commit()
        assertTrue(manager.writeConfig(app))
        assertTrue(manager.publishGrant(app))
        val elapsed = android.os.SystemClock.elapsedRealtime()
        manager.statusFile(app).writeText("""{"schemaVersion":7,"scriptRevision":1,"boot":7,"pid":12,"elapsed":${elapsed / 1000},"lastAction":"healthy","connected":true}""")
        val health = AutoSkipHealthState(serviceConnected = true, lastHeartbeatAt = System.currentTimeMillis(),
            heartbeatElapsed = elapsed)
        AutoSkipHealth.stateFile(app).writeText(health.toJson().put("boot", 7).toString())
        assertEquals(R.string.watch_unknown, DaemonDiagnostics.read(app, null).label)
        val live = KeepAliveState.live(app)
        assertFalse(live.bound)
        assertEquals(R.string.watch_unknown, DaemonDiagnostics.read(app, live).label)
        assertEquals(R.string.watch_healthy, DaemonDiagnostics.read(app, live.copy(bound = true, ready = true)).label)
    }

    @Test fun appAndRootLogsMergeAndClearWithoutRawDetails() {
        DaemonDiagnostics.record(app, "engine_retry")
        DaemonDiagnostics.record(app, "unexpected secret")
        manager.logFile(app).writeText("2020-12-21 08:00:00 manual_check\n")
        await { DaemonDiagnostics.logs(app).size == 2 }
        val entries = DaemonDiagnostics.logs(app)
        assertTrue(entries.first().endsWith(app.getString(R.string.watch_retry)))
        assertTrue(entries.last().endsWith(app.getString(R.string.watch_manual)))
        DaemonDiagnostics.clear(app)
        assertTrue(DaemonDiagnostics.logs(app).isEmpty())
    }

    @Test fun light() = logs("light")
    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp-night-xhdpi")
    fun dark() = logs("dark")

    private fun logs(style: String) {
        val file = manager.logFile(app)
        file.writeText("2026-12-21 08:00:00 healthy token=hidden\n2026-12-21 08:01:00 secret\n")
        assertTrue(DaemonDiagnostics.logs(app).isEmpty())
        val events = listOf("starting", "startup_grace", "healthy", "recovery_started", "rebind_verified", "healthy")
        file.appendText(events.mapIndexed { i, name -> "2026-12-21 08:0$i:00 $name\n" }.joinToString(""))
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "daemonLogs")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            fun button(id: Int) = root.allViews.filterIsInstance<TextView>().firstOrNull { it.text == screen.getString(id) }
            await { button(R.string.watch_copy) != null }
            root.captureDashboard("daemon-logs-$style", 844)
            button(R.string.watch_copy)!!.performClick()
            val clip = screen.getSystemService(android.content.ClipboardManager::class.java)!!
            val text = clip.primaryClip!!.getItemAt(0).text.toString()
            assertTrue(text.startsWith("2026-12-21 08:05:00"))
            assertEquals(6, text.lines().size)
            assertFalse(text.contains("hidden") || text.contains("secret"))
            file.appendText("2026-12-21 08:06:00 healthy\n".repeat(105))
            assertEquals(100, DaemonDiagnostics.logs(app).size)
            button(R.string.auto_skip_clear_logs)!!.performClick()
            val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { button(R.string.watch_empty) != null }
            assertFalse(file.exists())
        }
    }

    private fun await(done: () -> Boolean) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        error("Watchdog page did not settle")
    }
}
