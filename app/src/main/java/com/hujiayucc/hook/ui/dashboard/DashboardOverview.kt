package com.hujiayucc.hook.ui.dashboard

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import com.google.android.material.R.attr
import com.hujiayucc.hook.R
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.autoskip.FeatureHub
import com.hujiayucc.hook.ui.activity.MainActivity
import org.json.JSONObject
import java.text.NumberFormat

private fun LinearLayout.column(view: View, weight: Float = 1f) =
    addView(view, LinearLayout.LayoutParams(0, WRAP_CONTENT, weight))

private fun LinearLayout.number(value: Long) =
    NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(value)

private fun LinearLayout.separator() {
    addView(View(context).apply { setBackgroundColor(color(attr.colorOutlineVariant)) },
        MATCH_PARENT, context.dp(1))
}

private val View.compact get() = resources.configuration.run { screenWidthDp < 360 || fontScale >= 1.3f }

internal fun LinearLayout.metrics(vararg values: Pair<Int, Int?>) {
    val host = context
    val counts = values.map { (_, value) -> value?.let { number(it.toLong()) } ?: "—" }
    val stack = compact || counts.any { it.length > 6 }
    val metrics = if (stack) host.dashboardColumn() else host.horizontal()
    metrics.background = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = host.dp(14).toFloat()
        setColor(host.getColor(R.color.accent_soft))
    }
    metrics.setPadding(host.dp(8), 0, host.dp(8), 0)
    for ((index, entry) in values.withIndex()) {
        val cell = if (stack) host.horizontal() else host.dashboardColumn()
        cell.gravity = Gravity.CENTER
        cell.setPadding(0, host.dp(6), 0, host.dp(6))
        val label = host.caption(host.getString(entry.first))
        val count = TextView(host).apply {
            text = counts[index]
            textSize = if (stack) 18f else 24f
            setTextColor(host.getColor(R.color.accent_ink))
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        if (stack) {
            cell.column(label)
            cell.addView(count)
            metrics.addView(cell)
        } else {
            label.gravity = Gravity.CENTER
            cell.addView(count)
            cell.addView(label)
            if (index > 0) metrics.addView(View(host).apply {
                setBackgroundColor(color(attr.colorOutlineVariant))
            }, host.dp(1), host.dp(32))
            metrics.column(cell)
        }
    }
    addView(metrics)
}
