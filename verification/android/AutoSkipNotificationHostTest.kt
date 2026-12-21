package com.hujiayucc.hook.autoskip

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.data.Data.prefsBridge
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowApplication
import org.robolectric.util.ReflectionHelpers

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AutoSkipNotificationHostTest {
    private val reader = "com.example.reader"
    private val plugin = "miui.systemui.plugin"
    private val rear = "com.xiaomi.subscreencenter"
    private lateinit var service: AutoSkipAccessibilityService
    private lateinit var accessibility: ShadowAccessibilityService
    private var previousProcess: String? = null

    @Before fun setUp() {
        previousProcess = Application.getProcessName()
        service = Robolectric.buildService(AutoSkipAccessibilityService::class.java).create().get()
        ShadowApplication.setProcessName(service.packageName)
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
        AccessFixture.sponsor()
        service.prefsBridge.edit().clear().putBoolean("autoSkipEnabled", true).putBoolean("autoSkipServiceKeepAlive", true).commit()
        shadowOf(service.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(service.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(service.packageName, true)
        accessibility = Shadow.extract(service)
    }

    @After fun tearDown() {
        if (::service.isInitialized) service.onDestroy()
        AccessFixture.clear()
        ShadowApplication.setProcessName(previousProcess)
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
    }

    private fun root(pkg: String?) {
        accessibility.setRootInActiveWindow(pkg?.let {
            AccessibilityNodeInfo.obtain().apply { packageName = it }
        })
    }

    private fun connect(pkg: String) {
        root(pkg)
        ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
        assertTrue(AutoSkipAccessibilityService.isConnectedInCurrentProcess())
    }

    private fun window(pkg: String?, from: String, type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
        root(pkg)
        service.onAccessibilityEvent(AccessibilityEvent.obtain(type).apply {
            packageName = from
            className = "example.MainActivity"
        })
    }

    private fun notification(): Notification? =
        shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(2601)

    private fun heartbeat() {
        ReflectionHelpers.setField(service, "lastNotificationRefreshAt", 0L)
        ReflectionHelpers.callInstanceMethod<Void>(service, "keepAliveTick")
    }

    @Test fun hidesAcrossBothPackagesAndRestoresEvenWhenReturningToSameApp() {
        connect(reader)
        assertEquals(reader, notification()?.extras?.getCharSequence(Notification.EXTRA_TITLE))
        val engine = ReflectionHelpers.getField<AutoSkipEngine>(service, "engine")
        window(plugin, plugin)
        assertNull(notification())
        assertTrue(accessibility.isForegroundStopped)
        window(rear, rear)
        window(rear, reader, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        heartbeat()
        AutoSkipAccessibilityService.refreshRunningNotification(service)
        AutoSkipAccessibilityService.refreshConnectedNotification()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(notification())
        assertTrue(AutoSkipAccessibilityService.isConnectedInCurrentProcess())
        assertSame(engine, ReflectionHelpers.getField<AutoSkipEngine>(service, "engine"))
        window(reader, reader)
        assertEquals(reader, notification()?.extras?.getCharSequence(Notification.EXTRA_TITLE))
        assertFalse(accessibility.isForegroundStopped)
    }

    @Test fun connectingOnRearScreenDoesNotPostAndBackgroundEventsDoNotHide() {
        connect(rear)
        assertNull(notification())
        window(null, reader, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        heartbeat()
        assertNull(notification())
        window(reader, rear)
        assertEquals(reader, notification()?.extras?.getCharSequence(Notification.EXTRA_TITLE))
        window(reader, plugin, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(reader, notification()?.extras?.getCharSequence(Notification.EXTRA_TITLE))
        window("com.android.systemui", "com.android.systemui")
        assertNotNull(notification())
    }

    @Test fun refreshUsesLiveWindowAndDoesNotReenableDisabledKeepAlive() {
        connect(reader)
        root(plugin)
        heartbeat()
        assertNull(notification())
        root(reader)
        heartbeat()
        assertNotNull(notification())
        window(rear, rear)
        AutoSkipSettings.setServiceKeepAliveEnabled(service, false)
        AutoSkipAccessibilityService.refreshRunningNotification(service)
        window(reader, reader)
        assertNull(notification())
    }

    @Test fun mainProcessRefreshGoesThroughPrivateBridgeAndRechecksActiveWindow() {
        Robolectric.setupContentProvider(SkipBridge::class.java)
        val info = requireNotNull(service.packageManager.resolveContentProvider(FeatureHub.bridge.authority!!, 0))
        assertFalse(info.exported)
        assertEquals(service.packageName + ":autoskip", info.processName)
        fun requestRefresh() {
            FeatureHub.requestNotificationRefresh(service)
            val pool = ReflectionHelpers.getStaticField<ExecutorService>(FeatureHub::class.java, "pool")
            pool.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
        connect(reader)
        assertNotNull(notification())
        root(rear)
        requestRefresh()
        assertNull(notification())
        root(reader)
        requestRefresh()
        assertNotNull(notification())
    }

    @Test fun disabledAndRevokedServicesRemainBoundButCannotRestartFromEvents() {
        connect(reader)
        AutoSkipSettings.setEnabled(service, false)
        window(reader, reader)
        heartbeat()
        val disabled = KeepAliveState.live(service)
        assertTrue(disabled.bound)
        assertFalse(disabled.ready || disabled.foreground)
        assertNull(notification())
        AutoSkipSettings.setEnabled(service, true)
        assertTrue(KeepAliveState.live(service).ready)
        AccessFixture.clear()
        AutoSkipAccessibilityService.onAccessChanged(service)
        window(reader, reader)
        assertFalse(KeepAliveState.live(service).ready)
        assertNull(notification())
        AccessFixture.sponsor()
        AutoSkipAccessibilityService.onAccessChanged(service)
        assertTrue(KeepAliveState.live(service).ready)
    }

    @Test fun pauseResumeAndBatteryChangesDoNotRequireRebinding() {
        connect(reader)
        SkipPolicy.pause(service, -1)
        assertTrue(KeepAliveState.live(service).paused)
        assertFalse(KeepAliveState.live(service).ready)
        assertNull(notification())
        SkipPolicy.pause(service, 0)
        assertNotNull(notification())
        val power = shadowOf(service.getSystemService(PowerManager::class.java))
        power.setIgnoringBatteryOptimizations(service.packageName, false)
        heartbeat()
        assertNull(notification())
        assertTrue(KeepAliveState.live(service).ready)
        assertEquals(com.hujiayucc.hook.R.string.watch_battery, DaemonDiagnostics.read(service).serviceAlert)
        power.setIgnoringBatteryOptimizations(service.packageName, true)
        AutoSkipAccessibilityService.refreshConnectedNotification()
        assertNotNull(notification())
        SkipPolicy.pause(service, 5)
        assertFalse(KeepAliveState.live(service).ready)
        assertEquals(service.getString(com.hujiayucc.hook.R.string.watch_paused),
            notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT))
    }

    @Test fun timedPauseResumesWithBothKeepAliveOptionsOff() {
        AutoSkipSettings.setServiceKeepAliveEnabled(service, false)
        service.featurePrefs().edit().putLong("pause", System.currentTimeMillis() + 1000L).commit()
        ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
        assertFalse(KeepAliveState.live(service).ready)
        // Robolectric advances Handler time independently of the JVM wall clock.
        // Move the persisted deadline past due without sending a refresh.
        service.featurePrefs().edit().putLong("pause", System.currentTimeMillis() - 1L).commit()
        shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS)
        assertTrue(KeepAliveState.live(service).ready)
        assertNull(notification())
    }

    @Test fun recoveryIsBoundedAndExplicitCheckCanRestartAfterExhaustion() {
        connect(reader)
        fun fail() {
            repeat(3) {
                ReflectionHelpers.callInstanceMethod<Void>(service, "handleServiceError",
                    ReflectionHelpers.ClassParameter.from(String::class.java, "test"),
                    ReflectionHelpers.ClassParameter.from(Throwable::class.java, IllegalStateException("test")))
            }
        }
        for (delay in listOf(2L, 5L, 15L)) {
            fail()
            window(reader, reader)
            assertTrue(KeepAliveState.live(service).recovering)
            assertNull(notification())
            shadowOf(Looper.getMainLooper()).idleFor(delay, TimeUnit.SECONDS)
            assertTrue(KeepAliveState.live(service).ready)
        }
        fail()
        assertFalse(KeepAliveState.live(service).recovering)
        heartbeat()
        window(reader, reader)
        assertFalse(KeepAliveState.live(service).ready)
        AutoSkipAccessibilityService.refreshConnectedNotification(retryFailed = true)
        assertTrue(KeepAliveState.live(service).ready)
        fail()
        service.onUnbind(null)
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertFalse(KeepAliveState.live(service).bound)
        assertFalse(KeepAliveState.live(service).ready)
        assertNull(notification())
    }

    @Test fun replacingServiceIgnoresLateDestroyAndUsesLiveIpc() {
        Robolectric.setupContentProvider(SkipBridge::class.java)
        connect(reader)
        val old = service
        service = Robolectric.buildService(AutoSkipAccessibilityService::class.java).create().get()
        accessibility = Shadow.extract(service)
        connect(reader)
        old.onDestroy()
        assertTrue(KeepAliveState.read(service)!!.ready)
        assertNotNull(notification())
        service.onUnbind(null)
        assertFalse(KeepAliveState.read(service)!!.bound)
    }

    @Test fun fallbackNotificationAlsoDisappears() {
        accessibility.setThrowInStartForeground(IllegalStateException("test fallback"))
        connect(reader)
        assertTrue(KeepAliveState.live(service).fallback)
        assertFalse(KeepAliveState.live(service).foreground)
        assertNotNull(notification())
        window(plugin, plugin)
        assertNull(notification())
        heartbeat()
        assertNull(notification())
        window(reader, reader)
        assertNotNull(notification())
    }
}
