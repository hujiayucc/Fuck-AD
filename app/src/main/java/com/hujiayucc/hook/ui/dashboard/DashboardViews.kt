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
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import com.google.android.material.R.attr
import java.time.LocalDate
import java.time.format.TextStyle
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

internal fun LinearLayout.panel(block: LinearLayout.() -> Unit) = dashboardGroup {
    setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
    block()
}

internal fun Context.horizontal() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

internal fun LinearLayout.heading(@StringRes label: Int, end: View? = null) {
    val header = context.horizontal()
    header.text(context.getString(label), true).layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    if (end != null) header.addView(end, WRAP_CONTENT, WRAP_CONTENT)
    addView(header, MATCH_PARENT, WRAP_CONTENT)
}

internal fun Context.caption(value: CharSequence) = TextView(this).apply {
    text = value
    textSize = 13f
    setTextColor(color(attr.colorOnSurfaceVariant))
}

internal fun TextView.badge(value: String, ink: Int, fill: Int? = null) {
    text = value
    textSize = 12f
    setTextColor(ink)
    setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
    background = GradientDrawable().apply {
        cornerRadius = context.dp(12).toFloat()
        setColor(fill ?: MaterialColors.layer(color(attr.colorSurface), ink, 0.11f))
    }
}

internal fun Context.dashboardButton(
    label: CharSequence, symbol: Int, primary: Boolean = false, onClick: () -> Unit
) = MaterialButton(this).apply {
    val ink = context.getColor(if (primary) R.color.on_theme else R.color.accent_ink)
    backgroundTintList = ColorStateList.valueOf(context.getColor(if (primary) R.color.theme else R.color.accent_soft))
    setTextColor(ink)
    text = label
    isAllCaps = false
    textSize = 14f
    setIconResource(symbol)
    iconTint = ColorStateList.valueOf(ink)
    iconSize = context.dp(20)
    iconPadding = context.dp(6)
    iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
    minHeight = context.dp(48)
    setPaddingRelative(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
    setOnClickListener { onClick() }
}

/** Common item for the full log and both dashboard previews. */
internal class HitLogRow(context: Context) : LinearLayout(context) {
    private val time = context.caption("")
    private val app = TextView(context)
    private val rule = context.caption("")

    init {
        val stacked = context.resources.configuration.run { screenWidthDp < 360 || fontScale >= 1.3f }
        orientation = if (stacked) VERTICAL else HORIZONTAL
        setPadding(0, context.dp(12), 0, context.dp(12))
        minimumHeight = context.dp(64)
        isScreenReaderFocusable = true
        time.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        time.setPaddingRelative(0, context.dp(if (stacked) 0 else 2), context.dp(12), 0)
        addView(time, WRAP_CONTENT, WRAP_CONTENT)
        val labels = context.dashboardColumn()
        app.textSize = 16f
        app.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        app.setTextColor(color(attr.colorOnSurface))
        rule.textSize = 14f
        rule.setPadding(0, context.dp(4), 0, 0)
        labels.addView(app)
        labels.addView(rule)
        addView(labels, if (stacked) LayoutParams(MATCH_PARENT, WRAP_CONTENT) else LayoutParams(0, WRAP_CONTENT, 1f))
    }

    fun bind(clock: String, name: String, title: String) {
        time.text = clock
        time.visibility = if (clock.isEmpty()) GONE else VISIBLE
        app.text = name
        rule.text = title
        rule.visibility = if (title.isEmpty()) GONE else VISIBLE
    }
}

internal fun Context.dashboardScroll(content: View) = ScrollView(this).apply {
    isFillViewport = true
    addView(content)
}

internal class DashboardWeekChart(context: Context, @StringRes label: Int, data: JSONArray?) : View(context) {
    private val values = List(7) { index -> data?.optLong(index)?.coerceAtLeast(0L) ?: 0L }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.theme)
    }
    private val tracks = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.layer(color(attr.colorSurfaceContainer), fill.color, 0.10f)
    }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        color = color(attr.colorOutline)
    }
    private val dates = List(7) {
        LocalDate.now().minusDays(6L - it).dayOfWeek.getDisplayName(TextStyle.NARROW, resources.configuration.locales[0])
    }
    private val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(attr.colorOnSurfaceVariant)
        textAlign = Paint.Align.CENTER
        textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }
    private val labelHeight = datePaint.fontSpacing.roundToInt() + context.dp(6)
    private val labelInset = datePaint.descent()
    private val padding = context.dp(3).toFloat()
    private val radius = context.dp(4).toFloat()
    private val maximum = values.maxOrNull()?.coerceAtLeast(1L) ?: 1L
    private val barHeight = context.dp(52)

    init {
        minimumHeight = barHeight + labelHeight
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(
            R.string.dashboard_week_accessibility, context.getString(label), values.joinToString()
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(context.dp(260), widthMeasureSpec), resolveSize(minimumHeight, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val column = width / 7f
        val bottom = height.toFloat() - labelHeight
        values.forEachIndexed { index, count ->
            canvas.drawText(dates[index], column * (index + 0.5f), height - labelInset, datePaint)
            val left = column * index + column / 5f
            val right = column * (index + 1) - column / 5f
            drawBar(canvas, left, right, padding, bottom, tracks)
            val top = (bottom - (bottom - padding) * count.toFloat() / maximum).coerceAtMost(bottom - padding)
            if (count > 0) {
                drawBar(canvas, left, right, top, bottom, fill)
                drawBar(canvas, left, right, top, bottom, edge)
            }
        }
    }

    private fun drawBar(canvas: Canvas, left: Float, right: Float, top: Float, bottom: Float, paint: Paint) {
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
    }
}
