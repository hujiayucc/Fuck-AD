package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

object DashboardSettings {
    internal fun preferences(context: Context) = context.applicationContext
        .getSharedPreferences("dashboard_settings", Context.MODE_PRIVATE)

    fun applyTheme(context: Context) {
        AppCompatDelegate.setDefaultNightMode(
            preferences(context).getInt("appearance", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        )
    }

    internal fun saveTheme(context: Context, mode: Int) {
        preferences(context).edit { putInt("appearance", mode) }
        applyTheme(context)
    }

    internal fun channel(context: Context) = preferences(context).getString("update_channel", "stable")
        .takeIf { it == "beta" } ?: "stable"

    internal fun updateChannel(context: Context, channel: String) =
        preferences(context).edit { putString("update_channel", channel) }
}
