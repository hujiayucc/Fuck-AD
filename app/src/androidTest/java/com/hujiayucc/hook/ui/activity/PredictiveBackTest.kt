package com.hujiayucc.hook.ui.activity

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.View
import androidx.activity.BackEventCompat
import androidx.appcompat.widget.Toolbar
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hujiayucc.hook.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PredictiveBackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val gesture = BackEventCompat(0f, 120f, 0.4f, BackEventCompat.EDGE_LEFT)

    @Test
    fun launcherUsesOpaqueWindow() {
        val context = instrumentation.targetContext
        val component = ComponentName(context, MainActivity::class.java)
        val theme = context.packageManager.getActivityInfo(component, 0).themeResource
        assertFalse(isTranslucent(ContextThemeWrapper(context, theme)))
    }

    private fun isTranslucent(context: Context): Boolean {
        val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
        return try {
            attrs.getBoolean(0, true)
        } finally {
            attrs.recycle()
        }
    }

    @Test
    fun taskRootOnlyConsumesBackWhileSearchIsExpanded() {
        ActivityScenario.launch(AppInfoActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertTrue(activity.isTaskRoot)
                assertFalse(isTranslucent(activity))
                val dispatcher = activity.onBackPressedDispatcher
                assertFalse(dispatcher.hasEnabledCallbacks())
                val search = activity.findViewById<Toolbar>(R.id.toolbar).menu.findItem(R.id.action_search)
                assertTrue(search.expandActionView())
                assertTrue(dispatcher.hasEnabledCallbacks())
                dispatcher.dispatchOnBackStarted(gesture)
                dispatcher.dispatchOnBackProgressed(gesture)
                assertEquals(0f, activity.findViewById<View>(R.id.main).translationX, 0f)
                dispatcher.dispatchOnBackCancelled()
                assertTrue(search.isActionViewExpanded)
                dispatcher.onBackPressed()
                assertFalse(search.isActionViewExpanded)
                assertFalse(dispatcher.hasEnabledCallbacks())
                assertFalse(activity.isFinishing)
            }
        }
    }

    @Test
    fun nestedPageStillTracksGestureAndGivesControlBackToRoot() {
        ActivityScenario.launch(AppInfoActivity::class.java).use { root ->
            val monitor = instrumentation.addMonitor(AppInfoActivity::class.java.name, null, false)
            val child = try {
                root.onActivity {
                    it.startActivity(Intent(it, AppInfoActivity::class.java).setAction(Intent.ACTION_VIEW))
                }
                instrumentation.waitForMonitorWithTimeout(monitor, 5000) as AppInfoActivity
            } finally {
                instrumentation.removeMonitor(monitor)
            }
            try {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    assertFalse(child.isTaskRoot)
                    assertTrue(isTranslucent(child))
                    val dispatcher = child.onBackPressedDispatcher
                    assertTrue(dispatcher.hasEnabledCallbacks())
                    dispatcher.dispatchOnBackStarted(gesture)
                    dispatcher.dispatchOnBackProgressed(gesture)
                    val page = child.findViewById<View>(R.id.main)
                    assertTrue(page.translationX > 0f)
                    assertEquals(1f, page.scaleX, 0f)
                    assertEquals(1f, page.scaleY, 0f)
                    dispatcher.dispatchOnBackCancelled()
                    assertFalse(child.isFinishing)
                }
            } finally {
                instrumentation.runOnMainSync { child.finish() }
            }
            instrumentation.waitForIdleSync()
            root.onActivity { assertFalse(it.onBackPressedDispatcher.hasEnabledCallbacks()) }
        }
    }
}
