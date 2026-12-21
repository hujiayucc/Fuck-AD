package com.hujiayucc.hook.ui.dashboard

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import androidx.core.graphics.ColorUtils
import com.hujiayucc.hook.R
import kotlin.math.abs
import kotlin.math.min

/** The track, selection and moving lens use the real menu bounds, excluding system insets. */
internal class NavigationGlass(private val bar: DashboardNavigationView) {
    private enum class Transition { LIFT, SETTLE, TRAVEL }

    private val dp = bar.resources.displayMetrics.density
    private val gap = bar.paddingBottom
    private val glass = DashboardGlass(bar, atTop = false)
    private val dark = glass.dark
    private val selection = bar.context.getColor(R.color.theme)
    private val face = LinearGradient(
        0f, 0f, 0.12f, 1f,
        if (dark) intArrayOf(0x42E2E8F6, 0x1BB7C0D2, 0x12DAE8FC, 0x30FFFFFF)
        else intArrayOf(0x4C80838B, 0x33777B86, 0x1684848A, 0x54FFFFFF),
        floatArrayOf(0f, 0.3f, 0.7f, 1f), Shader.TileMode.CLAMP
    )
    private val rim = LinearGradient(
        0f, 0f, 0.2f, 1f,
        intArrayOf(0xFAFFFFFF.toInt(), 0x55979C9F, 0x89FFFFFF.toInt(), Color.WHITE),
        floatArrayOf(0f, 0.3f, 0.58f, 1f), Shader.TileMode.CLAMP
    )
    private val gleam = RadialGradient(
        0f, 0f, 1f, if (dark) 0x58FFFFFF else 0xADFFFFFF.toInt(), Color.TRANSPARENT, Shader.TileMode.CLAMP
    )
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val transform = Matrix()
    private val track = RectF()
    private val lens = RectF()
    val path = Path()
    private var lensX = 0f
    private var fingerY = 0f
    private var tabWidth = 0f
    private var motion = 0f
    private var lastMove = 0L
    private var reveal = 0f
    private var transition = Transition.SETTLE
    private var startReveal = 0f
    private var startX = 0f
    private var distance = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        addUpdateListener {
            val t = it.animatedFraction
            // The pointer owns the position while lifting. Tap and release own it until settled.
            if (transition != Transition.LIFT) lensX = startX + distance * t
            reveal = when (transition) {
                Transition.LIFT -> startReveal + (1f - startReveal) * t
                Transition.SETTLE -> startReveal * (1f - t)
                Transition.TRAVEL -> {
                    val swell = 4f * t * (1f - t)
                    if (t < 0.5f) startReveal + (1f - startReveal) * swell else swell
                }
            }
            bar.invalidate()
        }
    }

    fun select(from: View, to: View) {
        val menu = to.parent as? View ?: return
        if (from.width <= 0 || to.width <= 0) {
            reset()
            return
        }
        // Retarget a moving capsule from its current position, including when reversing direction.
        if (!animator.isStarted) lensX = menu.left + from.left + from.width / 2f
        val destination = menu.left + to.left + to.width / 2f
        tabWidth = to.width.toFloat()
        val tabs = (abs(destination - lensX) / tabWidth).coerceAtMost(3f)
        animate(Transition.TRAVEL, destination, (200f + 35f * tabs).toLong())
    }

    fun show(x: Float, y: Float, width: Int) {
        lensX = x
        fingerY = y
        tabWidth = width.toFloat()
        motion = 0f
        lastMove = SystemClock.uptimeMillis()
        animate(Transition.LIFT, x, 155L)
    }

    fun move(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val elapsed = (now - lastMove).coerceAtLeast(8)
        motion = ((x - lensX) / (dp * elapsed)).coerceIn(-1f, 1f)
        lastMove = now
        lensX = x
        fingerY = y
        bar.invalidate()
    }

    fun hide(centerX: Float = lensX) = animate(Transition.SETTLE, centerX, 145L)

    private fun animate(type: Transition, centerX: Float, duration: Long) {
        animator.cancel()
        transition = type
        startX = lensX
        distance = centerX - startX
        startReveal = reveal
        if (!ValueAnimator.areAnimatorsEnabled()) {
            reveal = if (type == Transition.LIFT) 1f else 0f
            bar.invalidate()
            return
        }
        animator.duration = duration
        animator.start()
    }

    fun reset() {
        animator.cancel()
        motion = 0f
        if (reveal != 0f) {
            reveal = 0f
            bar.invalidate()
        }
    }

    fun drawBar(canvas: Canvas, checked: View): Boolean {
        val menu = checked.parent as? View ?: return false
        val top = bar.paddingTop.toFloat()
        val bottom = (bar.height - bar.paddingBottom).toFloat()
        if (bottom - top < 8 * dp || menu.width <= 0) return false
        val midY = (top + bottom) / 2f
        val traveling = transition == Transition.TRAVEL && animator.isStarted
        val lift = if (traveling) 0f else reveal
        val rise = 1.6f * dp * lift
        val expand = (2f + 7f * lift) * dp
        track.set(menu.left - expand, top - rise, menu.right + expand, bottom + rise)
        val safeBottom = min(bar.height.toFloat(), bottom + gap)

        glass.draw(canvas, track, bar.backdrop, safeBottom)
        paint.style = Paint.Style.FILL
        // Don't carry the previous frame's rim gradient into the selection or lens fill.
        paint.shader = null
        paint.color = selection
        // Tint the frost without hiding the blurred content beneath the selected tab.
        paint.alpha = ((if (dark) 36 else 68) * (1 - reveal)).toInt()
        val radius = (bottom - top) / 2f - 3f * dp
        if (!traveling || reveal <= 0f) {
            val x = if (traveling) lensX - checked.width / 2f else menu.left + checked.left.toFloat()
            canvas.drawRoundRect(x, midY - radius, x + checked.width, midY + radius, radius, radius, paint)
        }
        if (reveal <= 0f) return false

        // Elongate in the direction of travel, then relax without a running idle animation.
        val flow = if (traveling) {
            (distance / tabWidth).coerceIn(-1f, 1f) * reveal
        } else {
            val decay = (1f - (SystemClock.uptimeMillis() - lastMove) / 160f).coerceIn(0f, 1f)
            val speed = if (ValueAnimator.areAnimatorsEnabled()) motion * decay * decay else 0f
            if (abs(speed) > 0.005f) bar.postInvalidateOnAnimation()
            speed
        }
        val roomX = track.width() / 2f
        val roomY = min(midY, safeBottom - midY) - 1.5f * dp
        val stretch = if (traveling) 0.17f * abs(flow) else 0.17f * reveal + 0.08f * abs(flow)
        val halfW = min(roomX, tabWidth * (0.5f + stretch))
        val extraHeight = if (traveling) 1.5f else 7f - 2f * abs(flow)
        val halfH = min(roomY, radius + extraHeight * dp * reveal)
        val cx = track.centerX() + (lensX - track.centerX()).coerceIn(halfW - roomX, roomX - halfW)
        val cy = if (traveling) midY else midY + ((fingerY - midY) * 0.09f).coerceIn(halfH - roomY, roomY - halfH)
        lens.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        path.rewind()
        path.addRoundRect(lens, halfH, halfH, Path.Direction.CW)
        transform.setScale(lens.width(), lens.height())
        transform.postTranslate(lens.left, lens.top)
        face.setLocalMatrix(transform)
        rim.setLocalMatrix(transform)
        transform.setScale(halfW * 0.82f, halfH * 0.9f)
        transform.postTranslate(cx - halfW * (0.53f + flow * 0.3f), lens.top)
        gleam.setLocalMatrix(transform)
        if (traveling) {
            // Keep passing icons and labels intact. Only the finger-held lens refracts the menu.
            canvas.drawPath(path, paint)
            drawLensFill(canvas)
            drawRim(canvas)
            return false
        }
        return true
    }

    private fun drawLensFill(canvas: Canvas) {
        paint.color = ColorUtils.setAlphaComponent(glass.shell, (128 * reveal).toInt())
        canvas.drawPath(path, paint)
        paint.color = Color.WHITE
        paint.alpha = (255 * reveal).toInt()
        paint.shader = face
        canvas.drawPath(path, paint)
        paint.shader = gleam
        canvas.drawPath(path, paint)
    }

    /** Clip and refract the menu inside the lens without scaling the touch targets. */
    fun drawSurface(canvas: Canvas) {
        canvas.clipRect(0, 0, bar.width, bar.height - bar.paddingBottom + gap)
        drawLensFill(canvas)
        canvas.clipPath(path)
        val zoom = 1f + 0.045f * reveal
        canvas.scale(zoom, zoom, lens.centerX(), lens.centerY())
    }

    fun drawRim(canvas: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.shader = rim
        paint.alpha = ((if (dark) 168 else 255) * reveal).toInt()
        paint.strokeWidth = 1.55f * dp
        canvas.drawPath(path, paint)
    }
}
