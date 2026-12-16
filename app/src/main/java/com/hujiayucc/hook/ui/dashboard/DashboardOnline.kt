package com.hujiayucc.hook.ui.dashboard

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.activity.MainActivity
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal class DashboardOnline(private val host: MainActivity, private val api: DashboardApi) {
    private val prefs get() = DashboardSettings.preferences(host)
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)

    fun account() = host.dashboardOperation(work = {
        val session = session()
        session to session.request("GET", "/v5/account")
    }) { (session, reply) ->
        val subscribed = reply.optBoolean("emailNotifications")
        val email = reply.optString("email")
        showContent(R.string.dashboard_account_status) {
            text(email, prominent = true)
            text(host.getString(if (reply.optBoolean("paid")) R.string.dashboard_account_paid else R.string.dashboard_account_trial))
            text(host.getString(R.string.dashboard_device_quota, reply.optInt("deviceCount"), reply.optInt("deviceLimit")))
            val trialEnd = reply.optLong("trialExpiresAt")
            if (trialEnd > 0) text(host.getString(R.string.dashboard_trial_end, formatDate(trialEnd)))
            action(R.string.dashboard_devices) { devices(session) }
            action(R.string.dashboard_logins) { logins(session) }
            action(R.string.dashboard_email_preference) { emailNotifications(session, subscribed) }
        }
    }

    private fun devices(session: DashboardApi) = list(R.string.dashboard_devices, "/v5/account/devices", session) { device, account ->
        val row = this
        val name = device.optString("name").ifBlank { host.getString(R.string.dashboard_unknown) }
        text(name, prominent = true)
        val remove = action(R.string.dashboard_remove_device) {}
        remove.setOnClickListener {
            MaterialAlertDialogBuilder(host)
                .setTitle(R.string.dashboard_remove_device)
                .setMessage(host.getString(R.string.dashboard_remove_device_prompt, name))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.dashboard_remove_device) { _, _ ->
                    host.dashboardOperation(remove, work = {
                        account.request("POST", "/v5/account/unbind", JSONObject().put("deviceId", device.getString("id")))
                    }) {
                        (row.parent as? LinearLayout)?.removeView(row)
                        host.dashboardToast(R.string.dashboard_device_removed)
                        host.dashboardMessagesUpdated()
                    }
                }.show()
        }
    }

    private fun logins(session: DashboardApi) = list(R.string.dashboard_logins, "/v5/account/logins", session) { login, _ ->
        val name = when (login.optString("channel")) {
            "web" -> host.getString(R.string.dashboard_login_web)
            "author", "android" -> host.getString(R.string.dashboard_login_app)
            else -> host.getString(R.string.dashboard_unknown)
        }
        text(name, prominent = true)
        text(formatDate(login.optLong("createdAt")))
    }

    fun chooseRequests() {
        val choices = intArrayOf(R.string.dashboard_requests_mine, R.string.dashboard_requests_popular)
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_requests).setItems(
            choices.map(host::getString).toTypedArray()
        ) { _, index -> requests(index == 0) }.show()
    }

    private fun requests(mine: Boolean) = list(
        if (mine) R.string.dashboard_requests_mine else R.string.dashboard_requests_popular,
        if (mine) "/v5/submissions?mine=true" else "/v5/submissions?sort=votes"
    ) { submission, session ->
        text(submission.optString("appName"), prominent = true)
        text(submission.optString("packageName"))
        text(submission.optString("versionName"))
        text(host.getString(stateLabel(submission.optInt("state"))))
        submission.optString("reason").takeIf(String::isNotBlank)?.let { text(it) }
        fun voteCount(data: JSONObject): String {
            val count = data.optInt("votes")
            return host.resources.getQuantityString(R.plurals.dashboard_vote_count, count, count)
        }
        val votes = text(voteCount(submission))
        val id = submission.optLong("id")
        val button = action(if (submission.optBoolean("voted")) R.string.dashboard_voted else R.string.dashboard_vote) {}
        button.isEnabled = id > 0 && !submission.optBoolean("voted")
        button.setOnClickListener {
            host.dashboardOperation(button, work = {
                session.request("POST", "/v5/submissions/$id/vote")
                runCatching { session.request("GET", "/v5/submissions/$id") }
            }) { refreshed ->
                refreshed.getOrNull()?.let {
                    votes.text = voteCount(it)
                }
                button.setText(R.string.dashboard_voted)
                button.isEnabled = false
                host.dashboardToast(R.string.dashboard_voted)
            }
        }
    }

    fun submit(app: DashboardApp) {
        val versionCode = app.versionCode ?: return
        val body = JSONObject().put("appName", app.label).put("packageName", app.packageName)
            .put("versionName", app.installedVersion ?: versionCode.toString()).put("versionCode", versionCode)
        MaterialAlertDialogBuilder(host)
            .setTitle(R.string.dashboard_submit)
            .setMessage("${app.label}\n${app.packageName}\n${body.getString("versionName")} ($versionCode)")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.dashboard_send) { _, _ ->
                host.dashboardOperation(work = {
                    try {
                        api.request("POST", "/v5/submissions", body)
                        0L
                    } catch (failure: DashboardHttpException) {
                        val id = failure.body.optLong("id")
                        if (failure.status == 409 && id > 0) id else throw failure
                    }
                }) { duplicate ->
                    if (duplicate > 0) {
                        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_vote)
                            .setMessage(R.string.dashboard_already_requested)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.dashboard_vote) { _, _ -> vote(duplicate) }
                            .show()
                    } else host.dashboardToast(R.string.dashboard_submitted)
                }
            }.show()
    }

    private fun vote(id: Long, onSuccess: (JSONObject) -> Unit = {}) =
        host.dashboardOperation(work = { api.request("POST", "/v5/submissions/$id/vote") }) {
            host.dashboardToast(R.string.dashboard_voted)
            onSuccess(it)
        }

    fun feedback(packageName: String, ruleId: String?) {
        if (!PACKAGE_NAME.matches(packageName)) return
        val container = host.dashboardColumn().apply { setPadding(host.dp(20), 0, host.dp(20), 0) }
        container.text(packageName)
        val description = EditText(host).apply {
            setHint(R.string.dashboard_feedback_details)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(android.text.InputFilter.LengthFilter(1000))
            minLines = 3
        }
        container.addView(description)
        val dialog = MaterialAlertDialogBuilder(host)
            .setTitle(R.string.dashboard_feedback)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.dashboard_send, null).create()
        dialog.setOnShowListener {
            val submit = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            submit.setOnClickListener {
                val details = description.text.toString().trim()
                if (details.isEmpty()) {
                    description.error = host.getString(R.string.dashboard_required)
                    return@setOnClickListener
                }
                val body = JSONObject().put("packageName", packageName).put("description", details)
                if (!ruleId.isNullOrBlank()) body.put("ruleId", ruleId.take(200))
                host.dashboardOperation(submit, work = { api.request("POST", "/v5/submissions/feedback", body) }) {
                    dialog.dismiss()
                    host.dashboardToast(R.string.dashboard_submitted)
                }
            }
        }
        dialog.show()
    }

    fun messages() = list(R.string.dashboard_messages, "/v5/messages") { message, session ->
        val title = message.optString("title")
        val unread = !message.optBoolean("read")
        val heading = text(if (unread) host.getString(R.string.dashboard_message_unread, title) else title, true)
        text(formatDate(message.optLong("createdAt")))
        text(message.optString("body"))
        if (unread) {
            val id = message.getLong("id")
            val mark = action(R.string.dashboard_mark_read) {}
            mark.setOnClickListener {
                host.dashboardOperation(mark, work = { session.request("POST", "/v5/messages/$id/read") }) {
                    heading.text = title
                    mark.visibility = android.view.View.GONE
                    host.dashboardMessagesUpdated()
                }
            }
        }
    }

    fun fetchUnread(): Pair<Int, Long> {
        val result = api.request("GET", "/v5/messages?unread=true&size=1")
        val newest = result.optJSONArray("items")?.optJSONObject(0)?.optLong("id") ?: 0L
        return result.optInt("total") to newest
    }

    fun clearNotification(reset: Boolean = false) {
        host.getSystemService(NotificationManager::class.java)?.cancel(MESSAGE_NOTIFICATION_ID)
        if (reset) prefs.edit { remove("last_notification") }
    }

    fun notifyUnread(count: Int, newest: Long) {
        if (!prefs.getBoolean("message_notifications", true) || newest <= prefs.getLong("last_notification", 0L)) return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(host, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val manager = host.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val channel = NotificationChannel(MESSAGE_CHANNEL, host.getString(R.string.dashboard_messages), NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannel(channel)
        val destination = Intent(host, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_MESSAGES)
        val action = PendingIntent.getActivity(host, 0, destination, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(MESSAGE_NOTIFICATION_ID, NotificationCompat.Builder(host, MESSAGE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(host.getString(R.string.dashboard_messages))
            .setContentText(host.resources.getQuantityString(R.plurals.dashboard_unread_count, count, count))
            .setContentIntent(action)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .build())
        prefs.edit { putLong("last_notification", newest) }
    }

    private fun emailNotifications(session: DashboardApi, enabled: Boolean) {
        val options = intArrayOf(R.string.dashboard_option_off, R.string.dashboard_option_on)
        MaterialAlertDialogBuilder(host).setTitle(R.string.dashboard_email_preference)
            .setSingleChoiceItems(options.map(host::getString).toTypedArray(), if (enabled) 1 else 0) { dialog, index ->
                dialog.dismiss()
                host.dashboardOperation(work = {
                    session.request("POST", "/v5/messages/preferences", JSONObject().put("emailNotifications", index == 1))
                }) { host.dashboardToast(R.string.dashboard_saved) }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun list(
        title: Int,
        path: String,
        existing: DashboardApi? = null,
        render: LinearLayout.(JSONObject, DashboardApi) -> Unit
    ) {
        host.dashboardOperation(work = {
            val session = existing ?: session()
            session to session.request("GET", pagePath(path, 1))
        }) { (session, first) ->
            showContent(title) {
                fun appendPage(value: JSONObject, page: Int) {
                    val items = value.optJSONArray("items")
                    val total = value.optLong("total")
                    if (items == null || items.length() == 0) {
                        if (page == 1) text(host.getString(R.string.dashboard_empty))
                        return
                    }
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index) ?: continue
                        val box = host.dashboardColumn().apply {
                            setPadding(0, host.dp(8), 0, host.dp(8))
                            render(item, session)
                        }
                        addView(box)
                    }
                    if (page.toLong() * PAGE_SIZE < total) {
                        val more = action(R.string.dashboard_load_more) {}
                        more.setOnClickListener {
                            host.dashboardOperation(more, work = { session.request("GET", pagePath(path, page + 1)) }) { response ->
                                removeView(more)
                                appendPage(response, page + 1)
                            }
                        }
                    }
                }
                appendPage(first, 1)
            }
        }
    }

    private fun session(): DashboardApi =
        DashboardApi(host, api.token ?: throw DashboardHttpException(401, JSONObject()))

    private fun showContent(title: Int, render: LinearLayout.() -> Unit) {
        val column = host.dashboardColumn().apply {
            setPadding(host.dp(20), 0, host.dp(20), host.dp(12))
            render()
        }
        MaterialAlertDialogBuilder(host).setTitle(title).setView(host.dashboardScroll(column))
            .setPositiveButton(R.string.close, null).show()
    }

    private fun pagePath(path: String, page: Int) =
        path + (if (path.contains('?')) "&" else "?") + "page=$page&size=$PAGE_SIZE"

    private fun formatDate(time: Long) = if (time > 0) dates.format(Date(time)) else "—"

    private fun stateLabel(state: Int) = when (state) {
        1 -> R.string.dashboard_request_progress
        2 -> R.string.dashboard_request_completed
        3 -> R.string.dashboard_request_rejected
        else -> R.string.dashboard_request_pending
    }

    companion object {
        private const val PAGE_SIZE = 20
        private const val MESSAGE_CHANNEL = "support_updates"
        private const val MESSAGE_NOTIFICATION_ID = 308
        private val PACKAGE_NAME = Regex("[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)+")
    }
}
