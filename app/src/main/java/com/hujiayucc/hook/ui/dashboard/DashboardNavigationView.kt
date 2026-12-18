package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigation.NavigationBarView.OnItemSelectedListener

/** Material handles ordinary taps, keyboard navigation and accessibility actions. */
class DashboardNavigationView(context: Context, attrs: AttributeSet?) : BottomNavigationView(context, attrs) {
    private enum class Gesture { NATIVE, WAITING, SLIDING, CANCELLED }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val bounds = Rect()
    private val glass = NavigationGlass(this)
    private var selectionListener: OnItemSelectedListener? = null
    private var gesture = Gesture.NATIVE
        set(value) {
            if (field == Gesture.SLIDING || value == Gesture.SLIDING) {
                parent?.requestDisallowInterceptTouchEvent(value == Gesture.SLIDING)
            }
            field = value
        }
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    internal var backdrop: DashboardBody? = null
    private var preview: View? = null
        set(value) {
            field?.isActivated = false
            field = value
            value?.isActivated = true
        }

    init {
        // The floating glass surface and full-height selection pill are drawn below the menu.
        background = null
        // Material still exposes the previous selection until the listener accepts the new one.
        super.setOnItemSelectedListener { item ->
            val previous = selectedItemId
            val accepted = selectionListener?.onNavigationItemSelected(item) != false
            if (accepted && previous != item.itemId && gesture != Gesture.SLIDING && isLaidOut) {
                val from = findViewById<View>(previous)
                val to = findViewById<View>(item.itemId)
                if (from != null && to != null) glass.select(from, to)
            }
            accepted
        }
    }

    override fun setOnItemSelectedListener(listener: OnItemSelectedListener?) {
        selectionListener = listener
    }

    // Use actual item bounds: in landscape the menu may not fill the bar, and RTL reverses it.
    private fun tabAt(x: Float, y: Float): View? {
        if (!isEnabled || y < paddingTop || y >= height - paddingBottom) return null
        for (index in 0 until menu.size()) {
            val item = menu.getItem(index)
            if (!item.isVisible || !item.isEnabled) continue
            val tab = findViewById<View>(item.itemId) ?: continue
            if (tab.visibility != VISIBLE || !tab.isEnabled) continue
            tab.getDrawingRect(bounds)
            offsetDescendantRectToMyCoords(tab, bounds)
            if (x >= bounds.left && x < bounds.right && y >= bounds.top && y < bounds.bottom) return tab
        }
        return null
    }

    private val beginSlide = Runnable {
        if (gesture != Gesture.WAITING) return@Runnable
        val tab = tabAt(downX, downY) ?: return@Runnable cancelGesture()
        // End Material's pending click and tooltip before taking over the pointer stream.
        cancelNativePress()
        gesture = Gesture.SLIDING
        preview = tab
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        glass.show(downX, downY, tab.width)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            removeCallbacks(beginSlide)
            preview = null
            gesture = Gesture.NATIVE
            // The scrolling page continues underneath the rail and the system gesture inset.
            if (tabAt(event.x, event.y) == null) {
                gesture = Gesture.CANCELLED
                return true
            }
            if (event.pointerCount == 1 && event.buttonState == 0 &&
                context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled != true
            ) {
                downTime = event.downTime
                downX = event.x
                downY = event.y
                gesture = Gesture.WAITING
                postDelayed(beginSlide, ViewConfiguration.getLongPressTimeout().toLong())
            }
        }
        if (gesture == Gesture.NATIVE) return super.dispatchTouchEvent(event)
        if (gesture == Gesture.CANCELLED) return true
        if (event.pointerCount != 1 || action == MotionEvent.ACTION_CANCEL) {
            cancelGesture()
            return true
        }
        if (gesture == Gesture.WAITING) {
            val dx = event.x - downX
            val dy = event.y - downY
            if (dx * dx + dy * dy > touchSlop * touchSlop) {
                cancelGesture()
                return true
            }
            if (action == MotionEvent.ACTION_UP) {
                removeCallbacks(beginSlide)
                gesture = Gesture.NATIVE
            }
            return super.dispatchTouchEvent(event)
        }

        if (action == MotionEvent.ACTION_MOVE) {
            moveSlide(event.x, event.y)
        } else if (action == MotionEvent.ACTION_UP) {
            // Only a release over an enabled tab commits the selection.
            val tab = tabAt(event.x, event.y)
            if (tab == null) {
                cancelGesture()
                return true
            }
            preview = null
            glass.hide(bounds.exactCenterX())
            if (tab.id != selectedItemId) tab.performClick()
            gesture = Gesture.NATIVE
        }
        return true
    }

    private fun moveSlide(x: Float, y: Float) {
        val strip = menuViewGroup
        if (!isEnabled || strip.width <= 0 || strip.height <= 0) return cancelGesture()

        // Once held, follow horizontal movement even when the finger leaves the rail.
        val dragX = x.coerceIn(strip.left.toFloat(), strip.right - 1f)
        val dragY = y.coerceIn(strip.top.toFloat(), strip.bottom - 1f)
        val tab = tabAt(dragX, (strip.top + strip.bottom) / 2f)
        if (preview !== tab) {
            preview = tab
            if (tab != null) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        glass.move(dragX, dragY)
    }

    private fun cancelNativePress() {
        val cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, downX, downY, 0)
        try {
            super.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun cancelGesture() {
        removeCallbacks(beginSlide)
        if (gesture == Gesture.WAITING) cancelNativePress()
        if (gesture == Gesture.SLIDING) {
            preview = null
            glass.hide()
        }
        gesture = Gesture.CANCELLED
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus && gesture != Gesture.NATIVE) cancelGesture()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) glass.reset()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(beginSlide)
        gesture = Gesture.NATIVE
        preview = null
        glass.reset()
        super.onDetachedFromWindow()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val checked = findViewById<View>(selectedItemId)
        if (checked == null || !glass.drawBar(canvas, checked)) {
            super.dispatchDraw(canvas)
            return
        }
        // Reuse the menu's display list at a slightly larger scale inside the lens.
        val outside = canvas.save()
        canvas.clipOutPath(glass.path)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(outside)

        val inside = canvas.save()
        glass.drawSurface(canvas)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(inside)
        glass.drawRim(canvas)
    }
}
