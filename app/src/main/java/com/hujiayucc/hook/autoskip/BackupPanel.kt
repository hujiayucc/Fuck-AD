package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.AccessUi

import android.text.InputType
import com.hujiayucc.hook.R
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.util.Date

internal class BackupFiles(private val activity: ControlCenterActivity) {
    val save = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) activity.work({
            val config = ConfigVault(activity).export()
            requireNotNull(activity.contentResolver.openOutputStream(uri,"wt")).use { out ->
                out.write(config.toByteArray())
            }
        }) { activity.completed() }
    }
    val open = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) activity.reviewImport {
            val text = requireNotNull(activity.contentResolver.openInputStream(uri)).use { it.limitedText(MAX_CONFIG_BYTES) }
            PortableConfig(JSONObject(text))
        }
    }
}

private fun notifyBackup(context: android.content.Context, message: CharSequence) {
    Toast.makeText(context,message,Toast.LENGTH_LONG).show()
}

private fun ControlCenterActivity.completed() {
    notifyBackup(this,getString(R.string.skip_extra_backup_done))
    refresh()
}

private fun ControlCenterActivity.reviewImport(load: () -> PortableConfig) {
    if (!AccessUi.require(this)) return
    val vault = ConfigVault(this)
    work({
        val current = vault.export()
        Triple(load(),PortableConfig(JSONObject(current)),sha256(current))
    }) { (data,current,hash) ->
        val info = getString(R.string.skip_extra_backup_current) + "\n" + current.describe(this) +
            "\n\n" + getString(R.string.skip_extra_backup_after_import) + "\n" + data.describe(this) + "\n\n" +
            getString(R.string.skip_extra_backup_confirm_import)
        confirm(info) { work({ vault.restore(data,hash) }) { completed() } }
    }
}

private fun ControlCenterActivity.unlock() {
    val field = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isSaveEnabled = false
        hint = getString(R.string.skip_extra_backup_passphrase_hint)
    }
    MaterialAlertDialogBuilder(this).setTitle(getString(R.string.skip_extra_backup_sync_title))
        .setMessage(getString(R.string.skip_extra_backup_passphrase_help))
        .setView(field).setNegativeButton(android.R.string.cancel,null)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            val password = CharArray(field.length()) { field.text[it] }
            if (!AccessUi.require(this, cloud = true)) return@setPositiveButton
            field.text.clear()
            if (password.size !in 12..1024) {
                password.fill('\u0000')
                notifyBackup(this,field.hint)
                return@setPositiveButton
            }
            work({ CloudVault(this).preview(password) }) { preview ->
                val remote = preview.remote
                val info = getString(R.string.skip_extra_backup_local) + "\n" + preview.local.describe(this) +
                    "\n\n" + getString(R.string.skip_extra_backup_cloud_version, preview.version) + "\n" +
                    (remote?.describe(this) ?: getString(R.string.skip_extra_backup_no_snapshot)) +
                    "\n\n" + getString(R.string.skip_extra_backup_choose_copy)
                fun choose(local: Boolean) {
                    val prompt = if (local) getString(R.string.skip_extra_backup_overwrite_cloud)
                        else getString(R.string.skip_extra_backup_restore_cloud)
                    confirm(prompt) { work({ preview.apply.invoke(local) }) { completed() } }
                }
                val dialog = MaterialAlertDialogBuilder(this).setMessage(info)
                    .setNeutralButton(android.R.string.cancel,null)
                    .setPositiveButton(getString(R.string.skip_extra_backup_keep_local)) { _, _ -> choose(true) }
                if (remote != null) dialog.setNegativeButton(getString(R.string.skip_extra_backup_keep_cloud)) { _, _ -> choose(false) }
                dialog.show()
            }
        }.show()
}

internal fun ControlCenterActivity.renderBackup() {
    val vault = ConfigVault(this)
    val prefs = featurePrefs()
    label(getString(R.string.skip_extra_backup_contents))
    action(getString(R.string.skip_extra_backup_export)) { backupFiles.save.launch("fkad-config.json") }
    lockedAction(getString(R.string.skip_extra_backup_review_import)) { backupFiles.open.launch(arrayOf("application/json","text/plain","application/octet-stream")) }
    label(getString(R.string.skip_extra_backup_sync_help))
    val active = prefs.getBoolean("cloud",false)
    if (active) {
        val status = when (prefs.getString("cloudStatus","")) {
            "conflict" -> getString(R.string.skip_extra_backup_conflict)
            "account" -> getString(R.string.skip_extra_backup_account_changed)
            "error" -> getString(R.string.skip_extra_backup_sync_failed)
            else -> getString(R.string.skip_extra_backup_sync_enabled)
        }
        label("$status · v${prefs.getLong("cloudVersion",0)}\n${Date(prefs.getLong("cloudTime",0))}")
        lockedAction(getString(R.string.skip_extra_backup_sync_now), cloud = true) { work({ CloudVault(this).automatic() }) { refresh() } }
        action(getString(R.string.skip_extra_backup_disable_sync)) {
            confirm(getString(R.string.skip_extra_backup_keep_snapshot)) {
                work({ CloudVault(this).disable() }) { completed() }
            }
        }
    }
    lockedAction(if (active) getString(R.string.skip_extra_backup_choose_sync_copy) else getString(R.string.skip_extra_backup_enable_sync), cloud = true) { unlock() }
    lockedAction(getString(R.string.skip_extra_backup_delete_snapshot), cloud = true) {
        work({ CloudVault(this).deletion() }) { remove ->
            confirm(getString(R.string.skip_extra_backup_confirm_delete)) {
                work(remove) { completed() }
            }
        }
    }
    work(vault::hasPrevious) { available ->
        if (available) lockedAction(getString(R.string.skip_extra_backup_restore_previous)) { reviewImport(vault::previous) }
    }
}
