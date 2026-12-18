package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.FrameLayout

/** Keep the toolbar and its menu above the blurred page, outside the status bar inset. */
class DashboardTitleBar(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    internal var backdrop: DashboardBody? = null
    private val glass = DashboardGlass(this, atTop = true)
    private val bounds = RectF()

    override fun dispatchDraw(canvas: Canvas) {
        bounds.set(
            paddingLeft.toFloat(), paddingTop.toFloat(),
            (width - paddingRight).toFloat(), (height - paddingBottom).toFloat()
        )
        if (!bounds.isEmpty) glass.draw(canvas, bounds, backdrop)
        super.dispatchDraw(canvas)
    }
}
