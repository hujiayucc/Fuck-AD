package com.hujiayucc.hook.autoskip

import org.junit.Assert.*
import org.junit.Test

class AutoSkipWindowTrackerTest {
    private val tracker = AutoSkipWindowTracker()
    private fun enter(activity: String = "app.HomeActivity", id: Int = 1) =
        tracker.observe("app", id, activity, stateChanged = true, windowsChanged = false)
    private fun content(name: String = "app", id: Int = 1) =
        tracker.observe(name, id, "android.widget.Button", stateChanged = false, windowsChanged = false)

    @Test fun contentCannotReplaceSensitiveActivity() {
        val login = enter("app.LoginActivity")
        assertSame(login, content())
        assertEquals("app.LoginActivity", tracker.current?.activity)
    }

    @Test fun returningToSameWindowDoesNotReviveOldWork() {
        val first = enter()!!
        enter("app.PayActivity")
        enter()
        assertFalse(tracker.matches(first, "app", 1))
        assertFalse(tracker.matches(tracker.current!!, "app", 2))
        assertFalse(tracker.matches(tracker.current!!, null, 1))
    }

    @Test fun differentPackageWindowOrDialogInvalidatesPendingClick() {
        val first = enter()!!
        assertNull(content("outside"))
        assertFalse(tracker.matches(first, "app", 1))
        assertNull(content())
        enter()
        assertNull(content(id = 2))
        enter()
        assertNull(enter("android.app.Dialog"))
        assertNull(content())
        assertNull(enter("app.AlertDialog"))
        assertNull(enter(id = -1))
    }

    @Test fun structuralChangesInvalidateTokenEvenWithoutPackage() {
        val first = enter()!!
        assertNull(tracker.observe("", -1, "", stateChanged = false, windowsChanged = true))
        assertFalse(tracker.matches(first, "app", 1))
        assertEquals("app.HomeActivity", content()?.activity)
    }

    @Test fun onlyReadOnlyChecksSurviveAnUnrelatedBackgroundContentStream() {
        val original = enter()!!
        fun background(id: Int, activeId: Int = 1) =
            tracker.observe("other", id, "android.view.View", false, false, "app", activeId)
        assertNull(background(8853))
        assertFalse(tracker.matches(original, "app", 1))
        assertNull(tracker.observe("other", 8853, "android.widget.FrameLayout", true, false, "app", 1))
        val checking = requireNotNull(tracker.observed)
        repeat(8) {
            assertNull(background(if (it % 2 == 0) 8853 else 8846))
            assertTrue(tracker.matchesForVerification(checking, "app", 1))
            assertFalse(tracker.matches(checking, "app", 1))
            assertNull(tracker.current)
        }
        tracker.observe("", 8853, "", false, true)
        assertFalse(tracker.matchesForVerification(checking, "app", 1))
        assertNull(tracker.current)
        assertNull(background(8853, activeId = 2))
        assertNull(tracker.observed)
    }

    @Test fun onlyTheKaraokeSplashDialogCanReplaceItsActivity() {
        val pkg = "com.tencent.karaoke"
        val dialog = "com.tencent.karaoke.module.splash.ui.SplashAdDialog"
        val base = tracker.observe(pkg, 10, "com.tencent.karaoke.module.splash.ui.SplashBaseActivity", true, false)!!
        assertNull(tracker.observe(pkg, 11, "android.widget.FrameLayout", false, false, pkg, 11))
        val popup = tracker.observe(pkg, 11, dialog, true, false, pkg, 11)!!
        assertEquals(base.appVisit, popup.appVisit)
        assertFalse(tracker.matches(base, pkg, 10))
        assertTrue(tracker.matches(popup, pkg, 11))
        assertNull(tracker.observe(pkg, 12, "com.tencent.karaoke.LoginDialog", true, false))
        assertFalse(tracker.matches(popup, pkg, 11))
        assertNull(tracker.observe("other", 12, dialog, true, false))
        assertNull(tracker.observe(pkg, 12, "other.SplashAdDialog", true, false))
    }

    @Test fun lateStartingWindowNeedsIndependentForegroundConfirmation() {
        fun enterPage() = tracker.observe("app", 1, "app.HomeActivity", true, false, eventTime = 614L)!!
        val page = enterPage()
        val placeholder = "android.widget.FrameLayout"
        assertNull(tracker.observe("app", 2, placeholder, true, false, "app", 1, 135L))
        assertFalse(tracker.matches(page, "app", 1))
        assertEquals(page.activity, content()?.activity)
        assertEquals(page.appVisit, tracker.current?.appVisit)
        assertNull(tracker.observe("previous.app", 3, placeholder, true, false, "app", 1, 73L))
        assertEquals(page.activity, content()?.activity)
        assertNull(tracker.observe("app", 1, placeholder, true, false, "app", 1, 560L))
        assertEquals(page.activity, content()?.activity)
        fun expectInvalid(pkg: String, id: Int, active: String, activeId: Int, time: Long = 135L) {
            enterPage()
            assertNull(tracker.observe(pkg, id, placeholder, true, false, active, activeId, time))
            assertNull(tracker.current)
        }
        expectInvalid("app", 1, "app", 1, 615L)
        expectInvalid("app", 2, "app", 2)
        expectInvalid("app", 2, "other", 1)
        expectInvalid("app", 2, "", -1)
        expectInvalid("other", 2, "app", 1, 614L)
        expectInvalid("app", 2, "app", 1, 0L)
        enterPage()
        assertNull(tracker.observe("app", 2, "android.app.Dialog", true, false, "app", 1, 100L))
        assertNull(tracker.current)
    }

    @Test fun dismissTargetsRequirePreciseLabelsAndClickability() {
        val match = AutoSkipMatch(text = listOf("关闭"), desc = listOf("Close"))
        assertFalse(isGenericDismissTarget("关闭账号", "Close", match, true))
        assertFalse(isGenericDismissTarget("关闭", null, match, false))
        assertTrue(isGenericDismissTarget(null, " close ", match, true))
        assertTrue(isAdLabel(" 广告 "))
        assertFalse(isAdLabel("关闭广告设置"))
    }

    @Test fun invalidSelectorsAreCachedAndOldEntriesEvicted() {
        val cache = SelectorCache<String>(2)
        var attempts = 0
        repeat(3) { assertNull(cache.getOrPut("bad") { attempts++; null }) }
        assertEquals(1, attempts)
        cache.getOrPut("one") { "first" }
        cache.getOrPut("two") { "second" }
        assertEquals("valid", cache.getOrPut("bad") { "valid" })
        assertNotNull(GkdSelectorParser("*[text=\"skip\"]").parse())
    }
}
