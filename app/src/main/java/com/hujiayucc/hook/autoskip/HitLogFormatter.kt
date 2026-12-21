package com.hujiayucc.hook.autoskip

import android.content.Context
import android.net.Uri
import com.hujiayucc.hook.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class HitLogEntry(val item: AutoSkipHitLog, val app: String, val title: String, val clock: String) {
    val line get() = "$clock $app $title"
}

/** One formatter per background read, shared by the log list and dashboard summaries. */
internal class HitLogFormatter(private val context: Context) {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val dateTime = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private val apps = mutableMapOf<String, String>()
    private val view by lazy { AutoSkipRuleRepository(context).viewState() }
    private val sources by lazy { view.sources.associateBy { it.id } }
    private val legacyRules by lazy { view.rules.associateBy { it.id } }

    fun entry(hit: AutoSkipHitLog): HitLogEntry {
        val app = apps.getOrPut(hit.packageName) {
            runCatching {
                val pm = context.packageManager
                @Suppress("DEPRECATION")
                pm.getApplicationLabel(pm.getApplicationInfo(hit.packageName, 0)).toString().singleLine()
            }.getOrNull().orEmpty().ifBlank { hit.packageName }
        }
        val source = sourceLabel(hit)
        // GKD group names often include the app (or subscription for global groups).
        val name = hit.ruleName.singleLine().ifBlank { hit.ruleId }
        val rule = if (name.substringBefore(" / ") in listOf(app, hit.packageName, source)) {
            name.substringAfter(" / ").ifBlank { name }
        } else name
        val title = "$source / $rule"
        val timestamp = Instant.ofEpochMilli(hit.time).atZone(zone)
        val clock = if (timestamp.toLocalDate() == today) time else dateTime
        return HitLogEntry(hit, app, title, clock.format(timestamp))
    }

    private fun sourceLabel(hit: AutoSkipHitLog): String {
        if (hit.sourceName.isNotBlank()) return hit.sourceName.singleLine()
        // Older rows only have the rule ID. Avoid attributing a reused ID to a different app or rule.
        val id = hit.sourceId.ifBlank {
            legacyRules[hit.ruleId]?.takeIf {
                it.name == hit.ruleName && (it.packageName == "*" || it.packageName == hit.packageName)
            }?.sourceId.orEmpty()
        }
        return when (id) {
            "builtin" -> context.getString(R.string.auto_skip_filter_builtin)
            "local" -> context.getString(R.string.auto_skip_filter_local)
            "" -> context.getString(R.string.dashboard_log_unknown_source)
            else -> {
                val feed = sources[id] ?: return context.getString(R.string.auto_skip_filter_subscription)
                feed.name.ifBlank {
                    if (feed.url == OFFICIAL_URL) context.getString(R.string.skip_extra_subscription_official)
                    else Uri.parse(feed.url).host.orEmpty().ifBlank { context.getString(R.string.auto_skip_filter_subscription) }
                }.singleLine()
            }
        }
    }

    private fun String.singleLine() = replace(WHITESPACE, " ").trim()

    private companion object {
        val WHITESPACE = Regex("\\s+")
    }
}
