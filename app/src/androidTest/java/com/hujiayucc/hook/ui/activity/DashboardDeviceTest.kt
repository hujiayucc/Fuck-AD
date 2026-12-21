package com.hujiayucc.hook.ui.activity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.dashboard.DashboardApp
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only run in the isolated build. Never open a listed application or change its scope. */
@RunWith(AndroidJUnit4::class)
class DashboardDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun lightDashboard() = checkDashboard(AppCompatDelegate.MODE_NIGHT_NO)

    @Test fun darkDashboard() = checkDashboard(AppCompatDelegate.MODE_NIGHT_YES)

    private fun checkDashboard(mode: Int) {
        val context = instrumentation.targetContext
        assumeTrue(context.packageName == "com.hujiayucc.hook.verification")
        val prefs = context.getSharedPreferences("dashboard_settings", Context.MODE_PRIVATE)
        val original = prefs.all["onboarding_seen"] as? Boolean
        val theme = AppCompatDelegate.getDefaultNightMode()
        try {
            prefs.edit().putBoolean("onboarding_seen", true).apply()
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(mode) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()
                checkSlideOutsideBar(scenario)
                for ((tab, page) in listOf(
                    R.id.dashboard_tab_profile to R.id.dashboard_account,
                    R.id.dashboard_tab_home to R.id.dashboard_home,
                    R.id.dashboard_tab_apps to R.id.dashboard_apps
                )) {
                    scenario.onActivity { activity ->
                        val item = activity.findViewById<View>(tab)
                        assertTrue(item.isShown)
                        item.performClick()
                        assertTrue(activity.findViewById<View>(page).isShown)
                    }
                    instrumentation.waitForIdleSync()
                }
                var count = 0
                val deadline = SystemClock.elapsedRealtime() + 20_000
                while (count == 0 && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(100)
                    scenario.onActivity { count = it.findViewById<ListView>(R.id.app_list).count }
                }
                assertTrue("App list did not load", count > 0)
                for (index in listOf(0, count / 2, count - 1, 0)) {
                    scenario.onActivity { it.findViewById<ListView>(R.id.app_list).setSelection(index) }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { activity ->
                        val list = activity.findViewById<ListView>(R.id.app_list)
                        assertTrue(index in list.firstVisiblePosition..list.lastVisiblePosition)
                        for (i in 0 until list.childCount) {
                            val app = list.getItemAtPosition(list.firstVisiblePosition + i) as DashboardApp
                            assertRow(list.getChildAt(i) as ViewGroup, app)
                        }
                        if (index == count - 1) {
                            val last = list.getChildAt(list.childCount - 1)
                            val nav = activity.findViewById<View>(R.id.dashboard_navigation)
                            val point = IntArray(2)
                            last.getLocationInWindow(point)
                            val end = point[1] + last.height
                            nav.getLocationInWindow(point)
                            assertTrue("Navigation obscures the final row", end <= point[1])
                        }
                    }
                }
            }
        } finally {
            val edit = prefs.edit()
            if (original == null) edit.remove("onboarding_seen") else edit.putBoolean("onboarding_seen", original)
            edit.apply()
            instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(theme) }
        }
    }

    private fun checkSlideOutsideBar(scenario: ActivityScenario<MainActivity>) {
        val home = R.id.dashboard_tab_home
        val rules = R.id.dashboard_tab_rules
        val downTime = SystemClock.uptimeMillis()
        fun touch(action: Int, tab: Int, outside: Boolean) {
            scenario.onActivity { activity ->
                val item = activity.findViewById<View>(tab)
                val pos = IntArray(2)
                item.getLocationInWindow(pos)
                val x = pos[0] + item.width / 2f
                val y = if (outside) pos[1] - 2f * item.height else pos[1] + item.height / 2f
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(activity.dispatchTouchEvent(event))
                } finally {
                    event.recycle()
                }
            }
        }

        val rest = navigationFrame(scenario)
        touch(MotionEvent.ACTION_DOWN, home, false)
        scenario.onActivity { assertTrue(it.findViewById<View>(home).isActivated) }
        touch(MotionEvent.ACTION_MOVE, rules, true)
        scenario.onActivity {
            assertTrue(it.findViewById<View>(rules).isActivated)
            assertTrue(it.findViewById<View>(R.id.dashboard_home).isShown)
        }
        assertFalse("Held lens should change the rendered bar", rest.sameAs(navigationFrame(scenario)))
        touch(MotionEvent.ACTION_UP, rules, true)
        scenario.onActivity {
            assertFalse(it.findViewById<View>(rules).isActivated)
            assertTrue(it.findViewById<View>(R.id.dashboard_rules).isShown)
            assertFalse(it.findViewById<View>(R.id.dashboard_home).isShown)
        }
    }

    private fun navigationFrame(scenario: ActivityScenario<MainActivity>): Bitmap {
        // Wait for the lift animation and read only the QA window's rendered navigation strip.
        SystemClock.sleep(250)
        val copied = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        lateinit var bitmap: Bitmap
        scenario.onActivity { activity ->
            val nav = activity.findViewById<View>(R.id.dashboard_navigation)
            assertTrue(nav.isHardwareAccelerated)
            val pos = IntArray(2)
            nav.getLocationInWindow(pos)
            val rect = Rect(pos[0], pos[1], pos[0] + nav.width, pos[1] + nav.height - nav.paddingBottom)
            bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, rect, bitmap, {
                result = it
                copied.countDown()
            }, Handler(Looper.getMainLooper()))
        }
        assertTrue(copied.await(3, TimeUnit.SECONDS))
        assertEquals(PixelCopy.SUCCESS, result)
        return bitmap
    }

    private fun assertRow(row: ViewGroup, app: DashboardApp) {
        val icon = row.findViewById<ImageView>(R.id.app_icon)
        assertNotNull(icon.drawable)
        if (app.icon != null) assertTrue("Recycled icon mismatch", icon.drawable === app.icon)
        if (!app.installed) {
            val context = row.context
            val lines = row.findViewById<TextView>(R.id.action).text.lines()
            assertEquals(context.getString(R.string.dashboard_missing), row.findViewById<TextView>(R.id.dashboard_app_status).text.toString())
            val versions = app.rule!!.versions
            val tested = versions.joinToString().ifEmpty { context.getString(R.string.dashboard_common_version) }
            assertEquals(context.getString(R.string.dashboard_tested_version, tested), lines.first())
        }
        val details = row.findViewById<View>(R.id.info_button)
        val toggle = row.findViewById<View>(R.id.switch_button)
        assertEquals(app.adapted, toggle.visibility == View.VISIBLE)
        assertTrue(details.isShown && details.hasOnClickListeners())
        val hit = Rect()
        details.getDrawingRect(hit)
        row.offsetDescendantRectToMyCoords(details, hit)
        assertTrue("Clipped details control", Rect(0, 0, row.width, row.height).contains(hit))
        assertTrue("Details target too small", hit.width() >= (48 * row.resources.displayMetrics.density).toInt())
        assertTrue("Details target is not aligned", kotlin.math.abs(icon.top + icon.height / 2 - hit.centerY()) <= 1)
    }
}
