package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import androidx.core.content.edit
import android.content.Context
import com.hujiayucc.hook.R
import android.content.Intent
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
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

internal fun ControlCenterActivity.renderSubscriptions() {
    val prefs = featurePrefs()
    val repository = AutoSkipRuleRepository(this)
    toggle(getString(R.string.skip_extra_subscription_simulate),SkipPolicy.dry(this), mayDisable = true) {
        prefs.edit { putBoolean("dry", it) }
        SkipPolicy.latestPreview = ""
        SkipPolicy.changed()
        refresh()
    }
    if (DeviceAccess.allowed && SkipPolicy.dry(this)) {
        label(SkipPolicy.latestPreview.ifBlank {
            getString(R.string.skip_extra_subscription_simulation_help)
        })
        lockedAction(getString(R.string.skip_extra_subscription_refresh_preview)) { refresh() }
    }
    lockedAction(getString(R.string.skip_extra_subscription_check_conflicts)) {
        work({ repository.detectConflicts() }) { issues ->
            MaterialAlertDialogBuilder(this).setTitle(getString(R.string.skip_extra_subscription_possible_conflicts, issues.size))
                .setMessage(issues.take(100).joinToString("\n").ifBlank { getString(R.string.skip_extra_subscription_no_conflicts) })
                .setPositiveButton(android.R.string.ok,null).show()
        }
    }
    action(getString(R.string.skip_extra_subscription_manage)) {
        startActivity(Intent(this,AutoSkipRulesActivity::class.java))
    }
    label(getString(R.string.skip_extra_subscription_refresh_help))
    fun preview(id: String) {
        work({repository.prepare(id)}) { update ->
            val message = describeUpdate(this,update)
            if (update.result.success) {
                confirm(message) {
                    work(update.applyUpdate) {
                        Toast.makeText(this,it.message,Toast.LENGTH_LONG).show()
                        refresh()
                    }
                }
            } else MaterialAlertDialogBuilder(this).setMessage(message).setPositiveButton(android.R.string.ok,null).show()
        }
    }
    work({ repository.sources().map { it to RuleHistory(this,it.id).versions() } }) { rows ->
        if (rows.none { it.first.url == OFFICIAL_URL }) {
            if (BuildConfig.RULE_PUBLIC_KEY.isBlank()) {
                label(getString(R.string.skip_extra_subscription_key_missing))
            } else lockedAction(getString(R.string.skip_extra_subscription_add_official)) {
                work({ repository.addSource(OFFICIAL_URL) }) { refresh() }
            }
        }
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT)
        rows.forEach { (source,versions) ->
            val id = source.id
            val title = if (source.url == OFFICIAL_URL) getString(R.string.skip_extra_subscription_official)
                else source.url.substringBefore('?').substringBefore('#').substringAfterLast('@')
            label(title + "\n" + source.lastResult)
            val time = prefs.getLong("checked:$id",0L)
            if (time > 0L) label(if (prefs.getBoolean("ok:$id",false))
                getString(R.string.skip_extra_subscription_update_success, date.format(Date(time))) else getString(R.string.skip_extra_subscription_update_failed, date.format(Date(time))))
            if (source.enabled) {
                lockedAction(getString(R.string.skip_extra_subscription_check_preview)) { preview(id) }
                toggle(getString(R.string.skip_extra_subscription_daily),prefs.getBoolean("auto:$id",false), mayDisable = true) {
                    prefs.edit { putBoolean("auto:$id", it) }
                }
                toggle(getString(R.string.skip_extra_subscription_wifi),prefs.getBoolean("wifi:$id",true)) {
                    prefs.edit { putBoolean("wifi:$id", it) }
                }
            }
            if (versions.isNotEmpty()) lockedAction(getString(R.string.skip_extra_subscription_rollback, versions.size)) {
                val times = versions.map { date.format(Date(it)) }.toTypedArray()
                MaterialAlertDialogBuilder(this).setItems(times) { _,index ->
                    confirm(getString(R.string.skip_extra_subscription_confirm_rollback) + "\n" + times[index]) {
                        work({repository.rollback(id,versions[index])}) { refresh() }
                    }
                }.show()
            }
        }
    }
}
