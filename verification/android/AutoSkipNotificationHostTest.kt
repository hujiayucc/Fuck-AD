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
        service.prefsBridge.edit().clear().putBoolean("autoSkipServiceKeepAlive", true).commit()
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

    @Test fun fallbackNotificationAlsoDisappears() {
        accessibility.setThrowInStartForeground(IllegalStateException("test fallback"))
        connect(reader)
        assertNotNull(notification())
        window(plugin, plugin)
        assertNull(notification())
        heartbeat()
        assertNull(notification())
        window(reader, reader)
        assertNotNull(notification())
    }
}
