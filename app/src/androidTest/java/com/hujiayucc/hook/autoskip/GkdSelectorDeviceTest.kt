package com.hujiayucc.hook.autoskip

import android.app.Presentation
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class GkdSelectorDeviceTest {
    @Test
    @SdkSuppress(minSdkVersion = 34)
    fun matchesRealViewsAndBuiltInRulesInAnIsolatedWindow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(context.packageName == "com.hujiayucc.hook.verification")
        val width = 720
        val height = 1280
        val matcher = GkdOfficialSelectorMatcher(width, height, GkdSelectorMatcher(width, height))
        val builtIn = AutoSkipRuleRepository(context).rules().single { it.id == "builtin.skip.top_right" }
        // Keep the real view hierarchy attached without starting an activity on the user's screen.
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).use { reader ->
            reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
            val displays = requireNotNull(context.getSystemService(DisplayManager::class.java))
            val display = requireNotNull(displays.createVirtualDisplay(
                "GKD test", width, height, 240, reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            ))
            var window: Presentation? = null
            try {
                lateinit var panel: LinearLayout
                val ready = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    val presentation = Presentation(context, display.display)
                    window = presentation
                    panel = LinearLayout(presentation.context).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(this.context).apply { text = "广告" })
                        addView(Button(this.context).apply { text = "跳过 3" })
                        doOnPreDraw { ready.countDown() }
                    }
                    presentation.setContentView(panel)
                    presentation.show()
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                lateinit var root: AccessibilityNodeInfo
                instrumentation.runOnMainSync {
                    root = panel.createAccessibilityNodeInfo().apply {
                        setQueryFromAppProcessEnabled(panel, true)
                    }
                }
                val snapshot = matcher.snapshot(root)
                assertTrue(matcher.hasAny(snapshot, listOf("[getChild(1).text='跳过 3']")))
                val label = matcher.findFirst(snapshot, listOf("@TextView + Button[text^='跳过']"), true, null)
                assertEquals("广告", label.node?.text?.toString())
                val result = AutoSkipRuleMatcher(width, height).findMatch(root, listOf(builtIn))
                assertEquals("跳过 3", result?.node?.text?.toString())
                assertTrue(requireNotNull(result).points.isNotEmpty())
            } finally {
                instrumentation.runOnMainSync { window?.dismiss() }
                display.release()
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 36)
    fun partialCheckStateIsNeitherTrueNorFalse() {
        val matcher = GkdOfficialSelectorMatcher(1000, 2000, GkdSelectorMatcher(1000, 2000))
        val node = AccessibilityNodeInfo().apply { isCheckable = true }
        for ((state, expected) in listOf(
            AccessibilityNodeInfo.CHECKED_STATE_FALSE to "false",
            AccessibilityNodeInfo.CHECKED_STATE_TRUE to "true",
            AccessibilityNodeInfo.CHECKED_STATE_PARTIAL to "null"
        )) {
            node.checked = state
            val snapshot = matcher.snapshot(node)
            for (value in listOf("null", "false", "true")) {
                assertEquals(expected == value, matcher.hasAny(snapshot, listOf("[checked=$value]")))
            }
        }
    }
}
