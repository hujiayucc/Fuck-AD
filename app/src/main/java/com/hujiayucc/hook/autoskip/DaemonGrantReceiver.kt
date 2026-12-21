package com.hujiayucc.hook.autoskip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.hujiayucc.hook.application.XYApplication
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Keep the initial local license check alive briefly. Never install, start or repair a daemon here. */
class DaemonGrantReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? XYApplication ?: return
        if (!AutoSkipDaemonManager.primaryUser() || app.initialGrantPublished.count == 0L) return
        val result = goAsync()
        thread(name = "WaitForLocalGrant") {
            try {
                if (AutoSkipDaemonManager.configFile(app).isFile) {
                    app.initialGrantPublished.await(6, TimeUnit.SECONDS)
                }
            } finally {
                result.finish()
            }
        }
    }
}
