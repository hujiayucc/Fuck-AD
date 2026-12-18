package com.hujiayucc.hook.autoskip

import org.junit.Assert.*
import org.junit.Test

class AutoSkipLaunchScanTest {
    private val tracker = AutoSkipWindowTracker()
    private val video = "com.tencent.qqlive"
    private val original = enter(video, 1, "com.tencent.qqlive.ona.activity.SplashHomeActivity")
    private val scan = AutoSkipLaunchScan(original, revision = 3, startedAt = 100L)

    private fun enter(pkg: String, id: Int, activity: String) =
        requireNotNull(tracker.observe(pkg, id, activity, stateChanged = true, windowsChanged = false))

    @Test fun launchChecksAreFiniteAndDoNotPlayMissedChecksBackToBack() {
        var now = 100L
        val checks = mutableListOf<Long>()
        repeat(6) {
            scan.nextDelay(now)?.let {
                assertTrue(it > 0)
                now += it
                checks.add(now)
            }
        }
        assertEquals(listOf(150L, 300L, 700L, 1350L, 2300L, 3400L), checks)
        assertNull(scan.nextDelay(now))
        val busy = AutoSkipLaunchScan(original, 3, 100L)
        assertEquals(50L, busy.nextDelay(100L))
        assertEquals(300L, busy.nextDelay(2000L))
        assertNull(busy.nextDelay(5000L))
    }

    @Test fun earlyLayoutReadIsRelativeToTheFirstRealSplashAndItsSeparateDialog() {
        val trigger = AutoSkipLaunchTrigger()
        val pkg = "com.tencent.karaoke"
        val page = enter(pkg, 2, "app.MainActivity")
        assertTrue(trigger.shouldStart(page))
        assertEquals(200L, AutoSkipLaunchScan(page, 3, 100L).nextDelay(100L))
        val base = enter(pkg, 3, "com.tencent.karaoke.module.splash.ui.SplashBaseActivity")
        assertTrue(trigger.shouldStart(base))
        assertFalse(trigger.shouldStart(enter(pkg, 3, base.activity)))
        val dialog = enter(pkg, 4, "com.tencent.karaoke.module.splash.ui.SplashAdDialog")
        assertTrue(trigger.shouldStart(dialog))
        assertEquals(50L, AutoSkipLaunchScan(dialog, 3, 980L).nextDelay(980L))
        assertFalse(trigger.shouldStart(enter(pkg, 4, dialog.activity)))
        assertFalse(trigger.shouldStart(enter(pkg, 5, page.activity)))
        val market = enter("com.xiaomi.market", 6, "com.xiaomi.market.business_ui.main.MarketTabActivity")
        assertTrue(trigger.shouldStart(market))
        assertEquals(50L, AutoSkipLaunchScan(market, 3, 1_400L).nextDelay(1_400L))
        assertTrue(trigger.shouldStart(enter(pkg, 4, dialog.activity)))
    }

    @Test fun structureRefreshRequiresANewTokenButDoesNotLoseTheLaunchScan() {
        assertNull(tracker.observe("", -1, "", false, true))
        val fresh = requireNotNull(tracker.current)
        assertFalse(tracker.matches(original, video, original.id))
        assertTrue(scan.isCurrent(fresh, 3, 300L))
        assertTrue(tracker.matches(fresh, video, original.id))
    }

    @Test fun unrelatedBackgroundUpdatePreservesOnlyTheVerifiedForegroundPage() {
        assertNull(tracker.observe("other.app", 4, "android.view.View", false, false, video, 1))
        val fresh = requireNotNull(tracker.current)
        assertNotSame(original, fresh)
        assertFalse(tracker.matches(original, video, 1))
        assertTrue(tracker.matches(fresh, video, 1))
        assertTrue(scan.isCurrent(fresh, 3, 300L))
        assertNull(tracker.observe("other.app", 4, "android.view.View", false, false, video, 2))
        assertNull(tracker.current)
    }

    @Test fun sameAppNewWindowAndUntrustedPagesNeverReuseTheOriginalActivity() {
        assertNull(tracker.observe(video, 2, "Button", false, false, video, 1))
        assertNull(tracker.current)
        enter(video, 1, original.activity)
        assertNull(tracker.observe("other.app", 2, "android.app.Dialog", true, false, video, 1))
        assertNull(tracker.current)
    }

    @Test fun cannotFollowTheUserToAnotherAppOrReturnToAReusedWindowId() {
        val other = enter("com.tencent.karaoke", 2, "com.tencent.karaoke.module.splash.ui.SplashBaseActivity")
        assertFalse(scan.isCurrent(other, 3, 350L))
        val returned = enter(video, original.id, original.activity)
        assertFalse(scan.isCurrent(returned, 3, 500L))
    }

    @Test fun policyChangeAndClockBoundsStopTheScan() {
        assertFalse(scan.isCurrent(original, 4, 400L))
        assertFalse(scan.isCurrent(original, 3, 99L))
        assertFalse(scan.isCurrent(original, 3, 3701L))
        assertNull(scan.nextDelay(99L))
    }

    @Test fun laterSplashPageOfTheSameVisitCanBeCheckedWithItsOwnToken() {
        val hot = enter(video, 2, "com.tencent.qqlive.qadsplash.template.QAdHotSplashActivity")
        assertTrue(scan.isCurrent(hot, 3, 1000L))
        assertFalse(tracker.matches(original, video, 2))
    }

    @Test fun speculativeCheckCannotDisplacePendingNormalEvents() {
        val gate = LatestPendingGate<String>()
        assertEquals("original", gate.offer("original"))
        assertNull(gate.offer("content"))
        assertNull(gate.offerIfIdle("speculative"))
        assertEquals("content", gate.complete())
        assertNull(gate.complete())
        assertEquals("speculative", gate.offerIfIdle("speculative"))
        assertNull(gate.offer("new page"))
        assertEquals("new page", gate.complete())
    }

    @Test fun identicalBuiltinRuleDoesNotShareCooldownBetweenApps() {
        val rule = AutoSkipRule(
            BUILTIN_SKIP_ID, "skip", true, "*", "*", 80, 3000L, 80L,
            AutoSkipMatch(), AutoSkipAction(), AutoSkipRuleSource.BUILTIN
        )
        assertTrue(rule.isBuiltinSkip)
        assertFalse(rule.copy(source = AutoSkipRuleSource.LOCAL).isBuiltinSkip)
        assertFalse(rule.copy(id = "builtin.close.top_right").isBuiltinSkip)
        assertNotEquals(ruleCooldownKey(video, rule), ruleCooldownKey("com.tencent.karaoke", rule))
        assertEquals(ruleCooldownKey(video, rule), ruleCooldownKey(video, rule.copy()))
    }
}
