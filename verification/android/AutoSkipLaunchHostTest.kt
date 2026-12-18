package com.hujiayucc.hook.autoskip

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Application
import android.app.KeyguardManager
import android.graphics.Rect
import android.os.Handler
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.data.Data.prefsBridge
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowApplication
import org.robolectric.util.ReflectionHelpers

/** Drives the real event, delay, policy, matcher and dispatch chain without touching a device. */
@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [AutoSkipLaunchHostTest.Gestures::class])
class AutoSkipLaunchHostTest {
    class Service : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    @Implements(AccessibilityService::class)
    class Gestures : ShadowAccessibilityService() {
        val dispatched = LinkedBlockingQueue<GestureDescription>()
        @Volatile var unavailableRoots = 0

        @Implementation
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
            if (unavailableRoots == 0) return super.getRootInActiveWindow()
            unavailableRoots--
            return null
        }

        @Implementation
        override fun dispatchGesture(
            gesture: GestureDescription,
            callback: AccessibilityService.GestureResultCallback?,
            handler: Handler?
        ): Boolean {
            callback?.onCompleted(gesture)
            dispatched.add(gesture)
            return true
        }
    }

    private var pkg = "com.tencent.qqlive"
    private lateinit var service: Service
    private lateinit var engine: AutoSkipEngine
    private lateinit var gestures: Gestures
    private lateinit var worker: ScheduledThreadPoolExecutor
    private val errors = LinkedBlockingQueue<Throwable>()
    private var previousProcess: String? = null

    @Before fun setup() {
        previousProcess = Application.getProcessName()
        service = Robolectric.buildService(Service::class.java).create().get()
        ShadowApplication.setProcessName(service.packageName)
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
        AccessFixture.sponsor()
        service.prefsBridge.edit().clear().putBoolean("autoSkipEnabled", true)
            .putString("autoSkipAppMode", "blacklist").commit()
        gestures = Shadow.extract(service)
        engine = AutoSkipEngine(service) { _, error -> errors.add(error) }
        worker = ReflectionHelpers.getField(engine, "executor")
        flush()
    }

    @After fun tearDown() {
        if (::engine.isInitialized) engine.shutdown()
        if (::worker.isInitialized) worker.awaitTermination(3, TimeUnit.SECONDS)
        logWriter().submit {}.get(10, TimeUnit.SECONDS)
        ReflectionHelpers.getStaticField<ActivityLedger?>(AutoSkipHitLogStore::class.java, "database")?.close()
        ReflectionHelpers.setStaticField(AutoSkipHitLogStore::class.java, "database", null)
        AccessFixture.clear()
        ShadowApplication.setProcessName(previousProcess)
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
    }

    private fun flush() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
        errors.poll()?.let { throw it }
    }

    private fun logWriter(): ThreadPoolExecutor =
        ReflectionHelpers.getStaticField(AutoSkipHitLogStore::class.java, "writer")

    private fun announce(
        type: Int,
        page: String = "com.tencent.qqlive.ona.activity.SplashHomeActivity",
        id: Int = 23,
        activeId: Int = id,
        sentAt: Long = 614L,
        fromPackage: String = pkg
    ) {
        val event = AccessibilityEvent.obtain(type)
        event.packageName = fromPackage
        event.className = page
        event.eventTime = sentAt
        ReflectionHelpers.setField(event, "mSourceWindowId", id)
        engine.onAccessibilityEvent(event, pkg, activeId)
        flush()
    }

    private fun displaySkipButton(
        refreshable: Boolean = true,
        id: Int = 23,
        literal: Boolean = false,
        dismissed: Boolean = false
    ) {
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).setId(id)
        fun node() = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            isVisibleToUser = true
            isEnabled = true
            shadowOf(this).setAccessibilityWindowInfo(window)
        }
        val root = node()
        val button = node().apply {
            className = "android.widget.TextView"
            when (pkg) {
                "com.tencent.karaoke" -> contentDescription = "3秒 | 跳过"
                "com.xiaomi.market" -> {
                    viewIdResourceName = "com.xiaomi.market:id/mimo_splash_skip_count_down"
                    isClickable = true
                }
                else -> text = "跳过（3秒）"
            }
            if (literal) {
                text = "跳过"
                isClickable = pkg == "com.tencent.qqlive"
                if (pkg == "com.tencent.karaoke") {
                    contentDescription = text
                    viewIdResourceName = "com.tencent.karaoke:id/nza"
                }
            }
            if (dismissed) text = "首页"
            val metrics = service.resources.displayMetrics
            val x = metrics.widthPixels
            val y = metrics.heightPixels
            setBoundsInScreen(Rect(x * 83 / 100, y * 8 / 100, x * 96 / 100, y * 12 / 100))
        }
        shadowOf(root).addChild(button)
        shadowOf(root).setRefreshReturnValue(refreshable)
        gestures.setRootInActiveWindow(root)
    }

    @Test fun videoLateTextAfterStructuralRefresh() =
        expectLateGesture("com.tencent.qqlive", "com.tencent.qqlive.ona.activity.SplashHomeActivity")

    @Test fun huyaHomeAdIsRecordedAndCountedOnceAfterBackgroundFrame() {
        pkg = "com.duowan.kiwi"
        checkRecordedGesture("com.duowan.kiwi.homepage.Homepage", expected = "confirmed")
    }

    @Test fun videoSplashIsCountedOnceEvenIfTheFirstTwoChecksLoseTheRoot() {
        checkRecordedGesture("com.tencent.qqlive.ona.activity.SplashHomeActivity",
            expected = "confirmed", unavailableRoots = 2)
    }

    @Test fun videoWithNoReadableRootNeverCountsTheDispatchedGesture() {
        checkRecordedGesture("com.tencent.qqlive.ona.activity.SplashHomeActivity",
            expected = "unverified", unavailableRoots = 3)
    }

    @Test fun stillVisibleHomeAdNeverCountsOrReceivesAnotherGestureAfterBackgroundFrame() {
        pkg = "com.duowan.kiwi"
        checkRecordedGesture("com.duowan.kiwi.homepage.Homepage", expected = "failed")
    }

    private fun checkRecordedGesture(page: String, expected: String, unavailableRoots: Int = 0) {
        service.featurePrefs().edit().putBoolean("legacyImported", true).commit()
        displaySkipButton(literal = true)
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, page)
        expectSingleGesture()
        gestures.unavailableRoots = unavailableRoots
        if (expected != "failed") displaySkipButton(dismissed = true)
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "android.widget.FrameLayout",
            id = 8853, activeId = 23, fromPackage = "other", sentAt = 1820L)
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, id = 8853, activeId = 23, fromPackage = "other")
        announce(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, page)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        var summary: JSONObject
        do {
            flush()
            summary = logWriter().submit<JSONObject> { AutoSkipHitLogStore.summary(service) }
                .get(10, TimeUnit.SECONDS)
            if (summary.getJSONArray("recent").length() > 0) break
            Thread.sleep(40)
        } while (System.nanoTime() < deadline)
        val recent = summary.getJSONArray("recent")
        assertEquals(1, recent.length())
        val hit = requireNotNull(AutoSkipHitLog.fromJson(recent.getJSONObject(0)))
        assertEquals(pkg, hit.packageName)
        assertEquals(expected, verificationKind(hit.result))
        val count = if (expected == "confirmed") 1 else 0
        assertEquals(count, summary.getInt("total"))
        assertEquals(count, summary.getInt("today"))
        assertEquals(count, summary.getJSONArray("ranking").length())
        if (count == 1) {
            val entry = summary.getJSONArray("ranking").getJSONObject(0)
            assertEquals(pkg, entry.getString("packageName"))
            assertEquals(1, entry.getInt("count"))
        }
        assertTrue(gestures.dispatched.isEmpty())
    }

    @Test fun karaokeLateDescriptionAfterStructuralRefresh() =
        expectLateGesture("com.tencent.karaoke", "com.tencent.karaoke.module.splash.ui.SplashBaseActivity")

    @Test fun marketLateCustomCountdownAfterStructuralRefresh() =
        expectLateGesture("com.xiaomi.market", "com.xiaomi.market.business_ui.main.MarketTabActivity")

    @Test fun karaokeSkipLabelIsInANewSplashDialogWindow() {
        pkg = "com.tencent.karaoke"
        val dialog = "com.tencent.karaoke.module.splash.ui.SplashAdDialog"
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.tencent.karaoke.module.splash.ui.SplashBaseActivity")
        announce(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "android.widget.FrameLayout", id = 24)
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, dialog, id = 24)
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "", id = 24)
        val allowed = AutoSkipRuleRepository(service).executableRules(pkg, dialog)
        assertEquals(listOf(BUILTIN_SKIP_ID), allowed.map { it.id })
        displaySkipButton(id = 24, literal = true)
        announce(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "android.widget.FrameLayout", id = 24)
        expectSingleGesture()
    }

    @Test fun videoStartingWindowCanArriveAfterTheSplashActivity() {
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "")
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "android.widget.FrameLayout", 22, 23, sentAt = 135L)
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "")
        displaySkipButton(literal = true)
        announce(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "android.view.View")
        expectSingleGesture()
    }

    @Test fun freshBackgroundWindowMayNotTriggerALaunchScanOrTap() {
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "android.widget.FrameLayout", 53, 23, 1820L, "other")
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "", 53, 23)
        displaySkipButton(literal = true)
        announce(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "android.view.View")
        expectNoGesture()
    }

    @Test fun marketLateStartingWindowDoesNotLoseSilentCountdown() {
        pkg = "com.xiaomi.market"
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.xiaomi.market.business_ui.main.MarketTabActivity")
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "android.widget.FrameLayout", 19, 23, 73L, "com.tencent.karaoke")
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "android.widget.FrameLayout", 22, 23, sentAt = 154L)
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "")
        displaySkipButton()
        expectSingleGesture()
    }

    @Test fun unknownDialogAfterKaraokeSplashCannotInheritItsPermission() {
        pkg = "com.tencent.karaoke"
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.tencent.karaoke.module.splash.ui.SplashAdDialog")
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "android.app.Dialog", id = 24)
        displaySkipButton(id = 24, literal = true)
        announce(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "android.widget.FrameLayout", id = 24)
        expectNoGesture()
    }

    @Test fun karaokeDialogRestrictsTheButtonAtEveryAttempt() {
        pkg = "com.tencent.karaoke"
        val page = AutoSkipWindow(pkg, 24, "com.tencent.karaoke.module.splash.ui.SplashAdDialog")
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).setId(page.id)
        val label = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            className = "android.widget.TextView"
            isVisibleToUser = true
            isEnabled = true
            text = "跳过"
            contentDescription = "跳过"
            shadowOf(this).setAccessibilityWindowInfo(window)
        }
        val area = Rect(1025, 215, 1171, 319)
        val matcher = AutoSkipRuleMatcher(1220, 2656)
        val skip = AutoSkipRuleRepository(service).rules().single { it.isBuiltinSkip }
        fun find(rule: AutoSkipRule = skip) = matcher.findWindowMatch(page, label, listOf(rule))
        label.setBoundsInScreen(area)
        val hit = requireNotNull(find())
        assertEquals(android.graphics.Point(1098, 267), hit.points.first())
        assertTrue(hit.points.all { area.contains(it.x, it.y) })
        assertNull(find(skip.copy(source = AutoSkipRuleSource.LOCAL)))
        label.setBoundsInScreen(Rect(300, 1600, 480, 1680))
        assertNull(find())
        label.setBoundsInScreen(Rect(550, 15, 1200, 400))
        assertNull(find())
        label.setBoundsInScreen(area)
        label.isEnabled = false
        assertNull(find())
        label.isEnabled = true
        label.packageName = "other"
        assertNull(find())
        label.packageName = pkg
        shadowOf(window).setId(25)
        assertNull(find())
    }

    private fun expectLateGesture(packageName: String, page: String) {
        pkg = packageName
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, page)
        announce(AccessibilityEvent.TYPE_WINDOWS_CHANGED, page)
        // No further content event. Only a bounded launch check can discover this control.
        displaySkipButton()
        expectSingleGesture()
    }

    private fun expectSingleGesture() {
        val gesture = gestures.dispatched.poll(5, TimeUnit.SECONDS)
        flush()
        assertNotNull("No gesture after late button in $pkg", gesture)
        assertEquals(1, gesture!!.strokeCount)
        assertTrue(gestures.dispatched.isEmpty())
    }

    @Test fun movingToProtectedPageStopsPendingLaunchChecks() {
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.tencent.qqlive.LoginActivity")
        displaySkipButton()
        expectNoGesture()
    }

    @Test fun disablingTheBuiltinRulePreventsLateGesture() {
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        service.featurePrefs().edit().putStringSet("except:$pkg", setOf(BUILTIN_SKIP_ID)).commit()
        displaySkipButton()
        expectNoGesture()
    }

    @Test fun staleLaunchRootIsNotTapped() {
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        displaySkipButton(refreshable = false)
        expectNoGesture()
    }

    @Test fun screenLockCancelsPendingLaunchChecks() {
        announce(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        val keyguard = checkNotNull(service.getSystemService(KeyguardManager::class.java))
        shadowOf(keyguard).setKeyguardLocked(true)
        try {
            displaySkipButton()
            expectNoGesture()
        } finally {
            shadowOf(keyguard).setKeyguardLocked(false)
        }
    }

    @Test fun builtinRetryNeverTapsTheAdCardAroundTheButton() {
        val card = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            isVisibleToUser = true
            isClickable = true
            setBoundsInScreen(Rect(0, 0, 320, 240))
        }
        val area = Rect(220, 30, 300, 66)
        val label = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            isVisibleToUser = true
            isEnabled = true
            text = "跳过"
            setBoundsInScreen(area)
        }
        shadowOf(card).addChild(label)
        shadowOf(card).setOnPerformActionListener { _, _ -> true }
        shadowOf(label).setOnPerformActionListener { _, _ -> false }
        val skip = AutoSkipRuleRepository(service).rules().single { it.isBuiltinSkip }
        val matcher = AutoSkipRuleMatcher(320, 640)
        val hit = requireNotNull(matcher.findMatch(card, listOf(skip)))
        assertTrue(hit.points.isNotEmpty())
        assertTrue(hit.points.all { area.contains(it.x, it.y) })

        val actionOnly = skip.copy(action = skip.action.copy(
            fallbackExecutors = listOf(AutoSkipClickExecutorType.ACCESSIBILITY_ACTION)
        ))
        val executor = AutoSkipClickExecutor(service)
        val config = AutoSkipSettings.runtimeConfig(service)
        assertFalse(executor.execute(actionOnly, hit.points, config) { label }.success)
        assertTrue(shadowOf(card).performedActions.isEmpty())
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), shadowOf(label).performedActions)

        // An explicitly configured custom rule retains its existing parent fallback.
        val custom = actionOnly.copy(source = AutoSkipRuleSource.LOCAL)
        assertTrue(executor.execute(custom, hit.points, config) { label }.success)
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), shadowOf(card).performedActions)
    }

    private fun expectNoGesture() {
        worker.schedule({}, 450L, TimeUnit.MILLISECONDS).get(3, TimeUnit.SECONDS)
        flush()
        assertTrue(gestures.dispatched.isEmpty())
    }
}
