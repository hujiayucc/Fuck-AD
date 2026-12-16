package com.hujiayucc.hook.data

import android.content.SharedPreferences

internal class TestPreferences(
    val values: MutableMap<String, String> = mutableMapOf()
) : SharedPreferences by FallbackSharedPreferences {
    override fun getString(key: String?, defValue: String?) = values[key] ?: defValue

    override fun edit(): SharedPreferences.Editor =
        object : SharedPreferences.Editor by FallbackSharedPreferences.edit() {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                values[requireNotNull(key)] = requireNotNull(value)
                return this
            }
        }
}
