package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.hujiayucc.hook.R
import org.json.JSONArray
import kotlin.math.roundToInt

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.dashboardColumn() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
}

internal fun LinearLayout.text(value: CharSequence, prominent: Boolean = false): TextView =
    TextView(context).apply {
        text = value
        textSize = if (prominent) 18f else 15f
        setTextColor(MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurface, 0xFF171717.toInt()))
        if (prominent) {
            setTypeface(typeface, Typeface.BOLD)
            isAccessibilityHeading = true
        }
        setPadding(0, context.dp(4), 0, context.dp(4))
        addView(this)
    }

internal fun LinearLayout.action(@StringRes label: Int, selected: (() -> Unit)): MaterialButton =
    action(context.getString(label), selected)

internal fun LinearLayout.action(label: CharSequence, selected: (() -> Unit)): MaterialButton =
    MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = label
        isAllCaps = false
        setOnClickListener { selected() }
        addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

internal fun LinearLayout.card(@StringRes title: Int, render: LinearLayout.() -> Unit) {
    val spacing = context.dp(16)
    val box = MaterialCardView(context).apply {
        radius = context.dp(20).toFloat()
        cardElevation = 0f
        setCardBackgroundColor(ColorStateList.valueOf(MaterialColors.getColor(
            context, com.google.android.material.R.attr.colorSurfaceContainer, 0xFFECECF1.toInt()
        )))
    }
    val content = context.dashboardColumn().apply {
        setPadding(spacing, context.dp(12), spacing, context.dp(12))
        text(context.getString(title), prominent = true)
        render()
    }
    box.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        setMargins(spacing, context.dp(8), spacing, context.dp(4))
    })
}

internal fun Context.dashboardScroll(content: View) = ScrollView(this).apply {
    isFillViewport = true
    addView(content)
}

internal class DashboardWeekChart(context: Context, @StringRes label: Int, data: JSONArray?) : View(context) {
    private val values = List(7) { index -> data?.optLong(index)?.coerceAtLeast(0L) ?: 0L }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, 0xFF384982.toInt())
    }
    private val tracks = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOutlineVariant, 0xFFC1C6D0.toInt())
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(
            R.string.dashboard_week_accessibility, context.getString(label), values.joinToString()
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(context.dp(260), widthMeasureSpec), resolveSize(context.dp(52), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val column = width / 7f
        val maximum = values.maxOrNull()?.coerceAtLeast(1L) ?: 1L
        val bottom = height.toFloat() - context.dp(2)
        values.forEachIndexed { index, count ->
            val left = column * index + column / 5f
            val right = column * (index + 1) - column / 5f
            drawBar(canvas, left, right, context.dp(2).toFloat(), bottom, tracks)
            val top = bottom * (1f - count.toFloat() / maximum.toFloat())
            if (count > 0) drawBar(canvas, left, right, top, bottom, fill)
        }
    }

    private fun drawBar(canvas: Canvas, left: Float, right: Float, top: Float, bottom: Float, paint: Paint) {
        val radius = context.dp(4).toFloat()
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
    }
}
