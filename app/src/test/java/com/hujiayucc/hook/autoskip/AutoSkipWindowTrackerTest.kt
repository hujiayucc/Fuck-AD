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
