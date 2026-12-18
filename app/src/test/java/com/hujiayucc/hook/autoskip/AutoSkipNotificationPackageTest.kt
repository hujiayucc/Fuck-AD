package com.hujiayucc.hook.autoskip

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSkipNotificationPackageTest {
    private val hiddenPackages = listOf("miui.systemui.plugin", "com.xiaomi.subscreencenter")

    @Test fun activeRootWinsOverUnrelatedWindowEventsInBothDirections() {
        for (pkg in hiddenPackages) {
            for (type in listOf(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_WINDOWS_CHANGED, AccessibilityEvent.TYPE_VIEW_FOCUSED
            )) {
                assertTrue(shouldHideAutoSkipNotification(pkg, type, "com.example.reader", false))
                assertFalse(shouldHideAutoSkipNotification("com.example.reader", type, pkg, true))
            }
        }
    }

    @Test fun noRootOnlyWindowStateCanChangeVisibility() {
        for (pkg in hiddenPackages) {
            assertTrue(shouldHideAutoSkipNotification("", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, pkg, false))
            assertFalse(shouldHideAutoSkipNotification("", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, pkg, false))
        }
        assertTrue(shouldHideAutoSkipNotification("", AccessibilityEvent.TYPE_VIEW_FOCUSED, "other", true))
        assertTrue(shouldHideAutoSkipNotification("", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "", true))
        assertTrue(shouldHideAutoSkipNotification("", 0, "", true))
        assertFalse(shouldHideAutoSkipNotification("", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "app", true))
    }

    @Test fun titleFilteringAndNotificationHidingHaveDifferentScopes() {
        for (pkg in listOf("android", "com.android.systemui", "com.miui.securitycenter",
            "miui.systemui.plugin.overlay", "com.xiaomi.subscreencenter.test")) {
            assertFalse(shouldHideAutoSkipNotification(pkg, 0, "", true))
        }
    }

    @Test
    fun windowStateChangeUsesEventPackage() {
        assertEquals(
            "com.example.next",
            selectNotificationTitlePackageName(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                eventPackageName = "com.example.next",
                activeWindowPackageName = "com.example.previous"
            )
        )
    }

    @Test
    fun windowListChangeUsesCurrentActiveWindow() {
        assertEquals(
            "com.example.next",
            selectNotificationTitlePackageName(
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                eventPackageName = "com.android.systemui",
                activeWindowPackageName = "com.example.next"
            )
        )
    }

    @Test
    fun contentEventDoesNotReplaceTitleWithBackgroundPackage() {
        assertEquals(
            "com.example.foreground",
            selectNotificationTitlePackageName(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                eventPackageName = "com.example.background",
                activeWindowPackageName = "com.example.foreground"
            )
        )
    }

    @Test
    fun missingActiveWindowFallsBackToEventPackage() {
        assertEquals(
            "com.example.next",
            selectNotificationTitlePackageName(
                AccessibilityEvent.TYPE_VIEW_FOCUSED,
                eventPackageName = "com.example.next",
                activeWindowPackageName = ""
            )
        )
    }

    @Test
    fun filteredSystemWindowFallsBackToAppEventPackage() {
        assertEquals(
            "com.example.next",
            selectNotificationTitlePackageName(
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                eventPackageName = "com.example.next",
                activeWindowPackageName = ""
            )
        )
    }
}
