package com.hujiayucc.hook.autoskip

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.TextUtils
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.edit
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import com.google.android.material.R.attr
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.AccessUi
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
import com.hujiayucc.hook.ui.dashboard.*
import java.text.DateFormat
import java.util.Date

internal fun describeUpdate(context: Context, update: AutoSkipRuleRepository.PreparedUpdate): String =
    buildString {
        val result = update.result
        appendLine("+${result.added}   Δ${result.changed}   −${result.removed}")
        appendLine(result.details.take(4000))
        if (update.overlaps.isNotEmpty()) {
            appendLine(context.getString(R.string.skip_extra_subscription_overlap))
            append(update.overlaps.take(25).joinToString("\n"))
        }
    }

internal fun ControlCenterActivity.renderSubscriptions(body: LinearLayout) {
    val repository = AutoSkipRuleRepository(this)
    val prefs = featurePrefs()
    val feeds = dashboardColumn()
    body.addView(feeds, MATCH_PARENT, WRAP_CONTENT)
    feeds.panel { addView(caption(getString(R.string.dashboard_loading))) }
    body.dashboardGroup {
        val settings = dashboardColumn().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
        addView(settings)
        settings.heading(R.string.feed_tools)
        toggle(getString(R.string.feed_preview), SkipPolicy.dry(this@renderSubscriptions),
            mayDisable = true, parent = settings) {
            prefs.edit { putBoolean("dry", it) }
            SkipPolicy.latestPreview = ""
            SkipPolicy.changed()
            refresh()
        }
        settings.addView(caption(getString(R.string.feed_preview_note)))
        if (DeviceAccess.allowed && SkipPolicy.dry(this@renderSubscriptions)) {
            settings.text(SkipPolicy.latestPreview.ifBlank { getString(R.string.skip_extra_subscription_simulation_help) })
            settings.addView(dashboardButton(getString(R.string.skip_extra_subscription_refresh_preview),
                R.drawable.dashboard_ic_refresh) { if (AccessUi.require(context)) refresh() })
        }
        profileDivider()
        addView(ProfileRow(context, R.string.skip_extra_subscription_check_conflicts,
            if (DeviceAccess.allowed) R.drawable.dashboard_ic_health else AuthorR.drawable.ic_access_lock) {
            if (AccessUi.require(context)) work({ repository.detectConflicts() }) { issues ->
                MaterialAlertDialogBuilder(this@renderSubscriptions)
                    .setTitle(getString(R.string.skip_extra_subscription_possible_conflicts, issues.size))
                    .setMessage(issues.take(100).joinToString("\n").ifBlank {
                        getString(R.string.skip_extra_subscription_no_conflicts)
                    }).setPositiveButton(android.R.string.ok, null).show()
            }
        })
        profileDivider()
        addView(ProfileRow(context, R.string.skip_extra_subscription_manage, R.drawable.dashboard_ic_rules) {
            startActivity(Intent(context, AutoSkipRulesActivity::class.java))
        })
    }
    body.addView(caption(getString(R.string.skip_extra_subscription_refresh_help)).apply {
        setPadding(dp(20), dp(10), dp(20), dp(8))
    })

    work({ repository.sources().map { it to RuleHistory(this, it.id).versions() } }, onFailure = {
        feeds.removeAllViews()
        feeds.panel {
            addView(caption(getString(R.string.dashboard_failure)))
            addView(dashboardButton(getString(R.string.dashboard_refresh), R.drawable.dashboard_ic_refresh) { refresh() })
        }
    }) { rows ->
        feeds.removeAllViews()
        val summary = dashboardColumn()
        fun updateCounts() {
            summary.removeAllViews()
            summary.metrics(
                R.string.overview_feeds to rows.size,
                R.string.auto_skip_source_state_enabled to rows.count { it.first.enabled },
                R.string.feed_auto to rows.count { (s, _) -> s.enabled && prefs.getBoolean("auto:${s.id}", false) }
            )
        }
        feeds.panel {
            heading(R.string.feed_overview)
            addView(summary)
            updateCounts()
            if (rows.isEmpty()) addView(caption(getString(R.string.auto_skip_no_subscriptions)))
            if (rows.none { it.first.url == OFFICIAL_URL }) {
                if (BuildConfig.RULE_PUBLIC_KEY.isBlank()) {
                    addView(caption(getString(R.string.skip_extra_subscription_key_missing)))
                } else {
                    addView(dashboardButton(AccessUi.lockedLabel(context, R.string.skip_extra_subscription_add_official),
                        R.drawable.dashboard_ic_feed, primary = true) {
                        if (AccessUi.require(context)) work({ repository.addSource(OFFICIAL_URL) }) { refresh() }
                    }, MATCH_PARENT, WRAP_CONTENT)
                }
            }
        }
        rows.forEach { (source, versions) ->
            feeds.dashboardGroup {
                renderSource(this, source, versions, repository, ::updateCounts)
            }
        }
    }
}

private fun ControlCenterActivity.renderSource(
    card: LinearLayout, source: AutoSkipRuleSourceConfig, versions: List<Long>,
    repository: AutoSkipRuleRepository, updateCounts: () -> Unit
) {
    val prefs = featurePrefs()
    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    val id = source.id
    val official = source.url == OFFICIAL_URL
    val host = Uri.parse(source.url).host.orEmpty()
    val title = if (official) getString(R.string.skip_extra_subscription_official)
        else source.name.replace(feedUrl) { host }.trim().ifBlank { host }.ifBlank { getString(R.string.auto_skip_filter_subscription) }
    val content = dashboardColumn().apply { setPadding(dp(16), dp(12), dp(16), dp(10)) }
    card.addView(content)
    content.addView(horizontal().apply {
        text(title, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            if (official) {
                val icon = getDrawable(R.drawable.dashboard_ic_feed)?.mutate()
                icon?.setTint(getColor(R.color.accent_ink))
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
                compoundDrawablePadding = dp(8)
            }
        }
        addView(caption("").apply {
            if (source.enabled) badge(getString(R.string.auto_skip_source_state_enabled), getColor(R.color.dashboard_success))
            else badge(getString(R.string.auto_skip_source_state_disabled), color(attr.colorOnSurfaceVariant))
        })
    })
    if (host.isNotBlank() && host != title) content.addView(caption(host))
    val updated = if (source.lastUpdateTime > 0) {
        getString(R.string.rule_updated, date.format(Date(source.lastUpdateTime)))
    } else getString(R.string.auto_skip_never_updated)
    content.addView(caption(updated).apply { setPadding(0, dp(10), 0, dp(2)) })
    if (source.lastResult.isNotBlank()) {
        // Network failures can include the request URL and private query parameters.
        val safe = source.lastResult.replace(source.url, host).replace(feedUrl, "…")
        val result = content.text(safe).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val more = caption(getString(R.string.feed_more)).apply {
            isVisible = false
            minimumHeight = dp(48)
            gravity = android.view.Gravity.CENTER_VERTICAL
            setTextColor(getColor(R.color.accent_ink))
            setOnClickListener {
                val expand = result.maxLines == 2
                result.maxLines = if (expand) Int.MAX_VALUE else 2
                setText(if (expand) R.string.feed_less else R.string.feed_more)
            }
        }
        content.addView(more)
        result.doOnLayout {
            more.isVisible = result.lineCount > 0 && result.layout.getEllipsisCount(result.lineCount - 1) > 0
        }
    }
    val checked = prefs.getLong("checked:$id", 0L)
    if (checked > 0L) {
        val ok = prefs.getBoolean("ok:$id", false)
        val label = if (ok) R.string.skip_extra_subscription_update_success else R.string.skip_extra_subscription_update_failed
        content.addView(caption(getString(label, date.format(Date(checked)))).apply {
            setTextColor(getColor(if (ok) R.color.dashboard_success else R.color.dashboard_warning))
        })
    }
    if (source.enabled) {
        val preview = dashboardButton(AccessUi.lockedLabel(this, R.string.skip_extra_subscription_check_preview),
            R.drawable.dashboard_ic_refresh) {
            if (AccessUi.require(this)) work({ repository.prepare(id) }) { update ->
                val message = describeUpdate(this, update)
                if (update.result.success) confirm(message) {
                    work(update.applyUpdate) {
                        Toast.makeText(this, it.message, Toast.LENGTH_LONG).show()
                        refresh()
                    }
                } else MaterialAlertDialogBuilder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
            }
        }
        content.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        toggle(getString(R.string.skip_extra_subscription_daily), prefs.getBoolean("auto:$id", false),
            mayDisable = true, parent = content) {
            prefs.edit { putBoolean("auto:$id", it) }
            updateCounts()
        }
        toggle(getString(R.string.skip_extra_subscription_wifi), prefs.getBoolean("wifi:$id", true), parent = content) {
            prefs.edit { putBoolean("wifi:$id", it) }
        }
    }
    if (versions.isNotEmpty()) {
        card.profileDivider()
        card.addView(ProfileRow(this, R.string.feed_history,
            if (DeviceAccess.allowed) R.drawable.dashboard_ic_logs else AuthorR.drawable.ic_access_lock,
            detail = versions.size.toString()) {
            if (AccessUi.require(this)) {
                val times = versions.map { date.format(Date(it)) }.toTypedArray()
                MaterialAlertDialogBuilder(this).setItems(times) { _, index ->
                    confirm(getString(R.string.skip_extra_subscription_confirm_rollback) + "\n" + times[index]) {
                        work({ repository.rollback(id, versions[index]) }) { refresh() }
                    }
                }.show()
            }
        })
    }
}

private val feedUrl = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
