package com.hujiayucc.hook.ui.dashboard

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.core.graphics.ColorUtils
import com.google.android.material.R
import com.google.android.material.color.MaterialColors

/** Shared resting surface. The moving lens belongs only to the navigation bar. */
internal class DashboardGlass(private val bar: View, private val atTop: Boolean) {
    private val dp = bar.resources.displayMetrics.density
    private val surface = MaterialColors.getColor(bar, R.attr.colorSurface)
    val dark = ColorUtils.calculateLuminance(surface) < 0.5
    val shell = if (dark) {
        ColorUtils.blendARGB(surface, MaterialColors.getColor(bar, R.attr.colorOnSurface), 0.085f)
    } else {
        ColorUtils.blendARGB(surface, Color.WHITE, 0.43f)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fade = LinearGradient(0f, 0f, 0f, 1f, Color.TRANSPARENT, surface, Shader.TileMode.CLAMP)
    private val transform = Matrix()
    private val outline = Path()

    fun draw(canvas: Canvas, bounds: RectF, backdrop: DashboardBody?, limit: Float = bar.height.toFloat()) {
        // Fade scrolling content out toward the status bar or system gesture handle.
        val center = bounds.centerY()
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        val edge = if (atTop) 0f else bar.height.toFloat()
        transform.setScale(1f, edge - center)
        transform.postTranslate(0f, center)
        fade.setLocalMatrix(transform)
        paint.shader = fade
        canvas.drawRect(0f, minOf(edge, center), bar.width.toFloat(), maxOf(edge, center), paint)
        paint.shader = null

        val clip = canvas.save()
        canvas.clipRect(0f, 0f, bar.width.toFloat(), limit)
        val radius = bounds.height() / 2f
        paint.color = shell
        paint.setShadowLayer(9f * dp, 0f, 2f * dp, if (dark) 0x60000000 else 0x240F172A)
        canvas.drawRoundRect(bounds, radius, radius, paint)
        paint.clearShadowLayer()
        outline.rewind()
        outline.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        val inner = canvas.save()
        canvas.clipPath(outline)
        if (backdrop?.drawFrost(canvas, bar, atTop) == true) {
            paint.color = ColorUtils.setAlphaComponent(shell, if (dark) 176 else 173)
            canvas.drawPath(outline, paint)
        }
        canvas.restoreToCount(inner)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.6f * dp
        paint.color = if (dark) 0x47FFFFFF else 0x39232A38
        canvas.drawPath(outline, paint)
        canvas.restoreToCount(clip)
    }
}
