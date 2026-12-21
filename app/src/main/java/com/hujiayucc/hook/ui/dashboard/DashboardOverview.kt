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

internal fun LinearLayout.homeOverview(
    host: MainActivity, data: JSONObject?, apps: Map<String, RankingApp>, diagnose: () -> Unit
) {
    panel {
        val paused = data?.optBoolean("paused") == true
        val (label, tint) = when {
            !DeviceAccess.allowed -> AuthorR.string.access_read_only to R.color.dashboard_warning
            data == null -> R.string.dashboard_loading to null
            !data.optBoolean("enabled") -> R.string.overview_off to null
            paused -> R.string.overview_paused to R.color.dashboard_warning
            else -> R.string.overview_on to R.color.dashboard_success
        }
        heading(R.string.dashboard_auto, context.caption("").apply {
            badge(host.getString(label), tint?.let(host::getColor) ?: color(attr.colorOnSurfaceVariant))
        })
        if (!DeviceAccess.allowed) addView(context.caption(host.getString(AuthorR.string.access_inactive)))
        data?.optString("daemon")?.takeIf { it.isNotBlank() }?.let { warning ->
            addView(host.dashboardButton(warning, R.drawable.dashboard_ic_health, onClick = host::dashboardOpenKeepAlive))
        }
        val pause = host.dashboardButton(AccessUi.lockedLabel(host, R.string.dashboard_pause),
            if (paused) R.drawable.dashboard_ic_play else R.drawable.dashboard_ic_pause, primary = true) {
            if (AccessUi.require(host)) FeatureHub.showPause(host)
        }
        val health = host.dashboardButton(host.getString(R.string.dashboard_health), R.drawable.dashboard_ic_health,
            onClick = diagnose)
        addView(context.horizontal().apply {
            setPadding(0, host.dp(8), 0, 0)
            val widest = maxOf(pause, health, compareBy { it.paint.measureText(it.text.toString()) })
            val half = (resources.configuration.screenWidthDp - 72) / 2
            if (compact || widest.paint.measureText(widest.text.toString()) + host.dp(52) > host.dp(half)) {
                orientation = LinearLayout.VERTICAL
                addView(pause, MATCH_PARENT, WRAP_CONTENT)
                addView(health, MATCH_PARENT, WRAP_CONTENT)
            } else {
                column(pause)
                addView(View(context), host.dp(8), 1)
                column(health)
            }
        })
    }
    panel {
        heading(R.string.dashboard_summary)
        when {
            data == null -> text(host.getString(R.string.dashboard_loading))
            !data.optBoolean("statsEnabled", true) -> {
                text(host.getString(R.string.dashboard_stats_off))
                addView(ProfileRow(host, R.string.dashboard_privacy, R.drawable.dashboard_ic_settings,
                    onClick = { FeatureHub.openPrivacy(host) }))
            }
            else -> statistics(data)
        }
    }
    if (data?.optBoolean("statsEnabled", true) == true) {
        ranking(data, "ranking", R.string.dashboard_rank, apps)
        ranking(data, "moduleRanking", R.string.dashboard_module_rank, apps)
    }
    recent(host, data, rules = false)
}

private fun LinearLayout.statistics(data: JSONObject) {
    val module = data.optBoolean("moduleAvailable")
    fun line(name: String, today: String, total: String, header: Boolean = false) {
        addView(context.horizontal().apply {
            setPadding(0, context.dp(5), 0, context.dp(5))
            column(context.caption(name), 1.1f)
            for (value in listOf(today, total)) column(context.caption(value).apply {
                gravity = Gravity.END
                if (!header) {
                    textSize = if (compact || value.length > 6) 15f else 18f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(color(attr.colorOnSurface))
                }
            })
        })
    }
    line("", context.getString(R.string.overview_today), context.getString(R.string.overview_total), true)
    line(context.getString(R.string.dashboard_auto), number(data.optLong("today")), number(data.optLong("total")))
    if (module) line(context.getString(R.string.dashboard_module),
        number(data.optLong("moduleToday")), number(data.optLong("moduleTotal")))
    else addView(context.caption(context.getString(R.string.dashboard_module_unavailable)))
    fun chart(label: Int, key: String) {
        val legend = context.caption(context.getString(label))
        legend.setPadding(0, context.dp(12), 0, context.dp(4))
        addView(legend)
        addView(DashboardWeekChart(context, label, data.optJSONArray(key)))
    }
    text(context.getString(R.string.dashboard_week), true).setPadding(0, context.dp(14), 0, 0)
    chart(R.string.dashboard_auto, "week")
    if (module) chart(R.string.dashboard_module, "moduleWeek")
}

private fun LinearLayout.ranking(data: JSONObject, key: String, title: Int, apps: Map<String, RankingApp>) {
    val items = data.optJSONArray(key) ?: return
    if (items.length() == 0) return
    panel {
        heading(title, context.caption(context.getString(R.string.dashboard_week)))
        for (index in 0 until minOf(RANK_LIMIT, items.length())) {
            val item = items.getJSONObject(index)
            val pkg = item.getString("packageName")
            val app = apps[pkg]
            val name = app?.label ?: pkg
            val hits = item.getLong("count")
            addView(context.horizontal().apply {
                minimumHeight = context.dp(52)
                contentDescription = context.getString(R.string.dashboard_count_app, name, hits)
                isScreenReaderFocusable = true
                addView(context.caption((index + 1).toString()).apply {
                    if (index < 3) {
                        setTextColor(context.getColor(R.color.on_theme))
                        gravity = Gravity.CENTER
                        minimumHeight = context.dp(24)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = context.dp(12).toFloat()
                            setColor(context.getColor(R.color.theme))
                        }
                        setTypeface(typeface, Typeface.BOLD)
                    }
                }, LinearLayout.LayoutParams(context.dp(24), WRAP_CONTENT).apply { marginEnd = context.dp(6) })
                addView(ImageView(context).apply {
                    if (app?.icon != null) setImageBitmap(app.icon) else setImageResource(R.mipmap.ic_default)
                }, context.dp(32), context.dp(32))
                column(TextView(context).apply {
                    text = name
                    textSize = 15f
                    setTextColor(color(attr.colorOnSurface))
                    setPadding(context.dp(12), context.dp(6), context.dp(8), context.dp(6))
                })
                addView(context.caption(context.getString(R.string.overview_count, number(hits))).apply {
                    maxWidth = context.dp(resources.configuration.screenWidthDp / 3)
                    gravity = Gravity.END
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(color(attr.colorOnSurface))
                })
            })
        }
    }
}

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

internal fun LinearLayout.ruleOverview(host: MainActivity, data: JSONObject?) {
    panel {
        val hint = if (DeviceAccess.allowed) null else host.caption(host.getString(AuthorR.string.access_read_only)).apply {
            setTextColor(host.getColor(R.color.accent_ink))
            minimumHeight = host.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { AccessUi.require(host) }
        }
        heading(R.string.overview_rule_overview, hint)
        fun count(key: String) = data?.takeIf { it.has(key) }?.optInt(key)
        metrics(
            R.string.overview_rule_total to count("rules"),
            R.string.overview_feeds to count("sources"),
            R.string.overview_skips to count("today")?.takeIf { data?.optBoolean("statsEnabled", true) == true }
        )
    }
    dashboardGroup {
        fun entry(label: Int, icon: Int, detail: Int, onClick: () -> Unit) {
            if (childCount > 0) profileDivider(56)
            addView(ProfileRow(host, label, icon, host.getString(detail), stacked = true, onClick = onClick))
        }
        entry(R.string.auto_skip_rules, R.drawable.dashboard_ic_rules,
            R.string.overview_rule_detail, host::dashboardOpenRules)
        entry(R.string.dashboard_subscriptions, R.drawable.dashboard_ic_feed, R.string.overview_feed_detail) {
            FeatureHub.openSubscriptions(host)
        }
        entry(R.string.auto_skip_hit_logs, R.drawable.dashboard_ic_logs, R.string.overview_log_detail) {
            FeatureHub.openLogs(host)
        }
    }
    recent(host, data, rules = true)
}

private fun LinearLayout.recent(host: MainActivity, data: JSONObject?, rules: Boolean) {
    val items = data?.optJSONArray("recent")
    val size = minOf(3, items?.length() ?: 0)
    if (rules && size == 0) return
    panel {
        heading(if (rules) R.string.overview_recent_hits else R.string.dashboard_activity,
            host.caption(host.getString(R.string.overview_view_all)).apply {
                setTextColor(host.getColor(R.color.accent_ink))
                minimumHeight = host.dp(48)
                gravity = Gravity.CENTER_VERTICAL
                val arrow = host.getDrawable(R.drawable.dashboard_ic_chevron)?.mutate()
                arrow?.setTint(currentTextColor)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, arrow, null)
                setOnClickListener { FeatureHub.openLogs(host) }
            })
        if (size == 0) addView(host.caption(host.getString(
            if (data == null) R.string.dashboard_loading else R.string.dashboard_empty)))
        for (i in 0 until size) {
            val item = items!!.getJSONObject(i)
            if (i > 0) separator()
            addView(HitLogRow(host).apply {
                bind(item.optString("displayTime"), item.optString("displayApp", item.optString("displayLine")),
                    item.optString("displayTitle"))
            })
        }
    }
}
