package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout

/** Only the page is recorded. Neither floating bar can sample itself or the other bar. */
class DashboardBody(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private val scene = RenderNode("Dashboard content")
    private val blurRadius = context.dp(14)
    // Each recorded bar retains a reference to its own strip, not a snapshot of it.
    private val titleFrost = frost("Title backdrop")
    private val navigationFrost = frost("Navigation backdrop")

    private fun frost(name: String) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        RenderNode(name).apply {
            val radius = blurRadius.toFloat()
            setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
        }
    } else null

    override fun dispatchDraw(canvas: Canvas) {
        if (navigationFrost == null || !canvas.isHardwareAccelerated || width == 0 || height == 0) {
            super.dispatchDraw(canvas)
            return
        }
        // Record the children once. Reuse their hardware display list without reading screen pixels.
        scene.setPosition(0, 0, width, height)
        val recording = scene.beginRecording()
        try {
            super.dispatchDraw(recording)
        } finally {
            scene.endRecording()
        }
        canvas.drawRenderNode(scene)
    }

    /** Apply the effect only to a strip around the bar, including a sampling margin. */
    internal fun drawFrost(canvas: Canvas, bar: View, atTop: Boolean): Boolean {
        val strip = (if (atTop) titleFrost else navigationFrost) ?: return false
        if (!canvas.isHardwareAccelerated || !scene.hasDisplayList()) return false
        val start = bar.paddingTop - blurRadius
        val end = bar.height - bar.paddingBottom + blurRadius
        if (end <= start) return false
        strip.setPosition(0, start, bar.width, end)
        val recording = strip.beginRecording()
        try {
            recording.translate((left - bar.left).toFloat(), (top - bar.top - start).toFloat())
            recording.drawRenderNode(scene)
        } finally {
            strip.endRecording()
        }
        canvas.drawRenderNode(strip)
        return true
    }

    override fun onDetachedFromWindow() {
        titleFrost?.discardDisplayList()
        navigationFrost?.discardDisplayList()
        scene.discardDisplayList()
        super.onDetachedFromWindow()
    }
}
