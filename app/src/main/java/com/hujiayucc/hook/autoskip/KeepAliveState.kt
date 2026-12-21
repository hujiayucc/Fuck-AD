package com.hujiayucc.hook.autoskip

import android.content.Context
import android.os.Bundle

/** A live snapshot from :autoskip. An IPC failure is distinct from a stopped service. */
internal data class KeepAliveState(
    val enabled: Boolean,
    val paused: Boolean,
    val authorized: Boolean,
    val bound: Boolean,
    val ready: Boolean,
    val recovering: Boolean,
    val foreground: Boolean,
    val fallback: Boolean,
    val hidden: Boolean,
    val battery: Boolean,
    val requested: Boolean,
    val notifications: Boolean
) {
    fun bundle() = Bundle().apply {
        putBoolean("enabled", enabled)
        putBoolean("paused", paused)
        putBoolean("authorized", authorized)
        putBoolean("bound", bound)
        putBoolean("ready", ready)
        putBoolean("recovering", recovering)
        putBoolean("foreground", foreground)
        putBoolean("fallback", fallback)
        putBoolean("hidden", hidden)
        putBoolean("battery", battery)
        putBoolean("requested", requested)
        putBoolean("notifications", notifications)
    }

    companion object {
        fun live(context: Context) = AutoSkipAccessibilityService.runtime(context)

        fun read(context: Context): KeepAliveState? = runCatching {
            val data = context.contentResolver.call(FeatureHub.bridge, "keepAlive", null, null)
                ?: return null
            if (!data.containsKey("bound")) return null
            KeepAliveState(
                enabled = data.getBoolean("enabled"),
                paused = data.getBoolean("paused"),
                authorized = data.getBoolean("authorized"),
                bound = data.getBoolean("bound"),
                ready = data.getBoolean("ready"),
                recovering = data.getBoolean("recovering"),
                foreground = data.getBoolean("foreground"),
                fallback = data.getBoolean("fallback"),
                hidden = data.getBoolean("hidden"),
                battery = data.getBoolean("battery"),
                requested = data.getBoolean("requested"),
                notifications = data.getBoolean("notifications")
            )
        }.getOrNull()
    }
}
