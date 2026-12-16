package com.hujiayucc.hook.data

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test

class SdkHookerConfigTest {
    @Test fun allSdkPathsRespectThePackageSettingAndRebinding() {
        val local = TestPreferences()
        val remote = TestPreferences()
        val config = SdkHookerConfig
        for (sdkId in config.sdkNames.keys) {
            config.setEnabled(remote, "app.a", sdkId, false)
            var installs = 0
            config.installIfEnabled(remote, "app.a", sdkId) { installs++ }
            assertEquals(0, installs)
            config.installIfEnabled(local, "app.a", sdkId) { installs++ }
            config.installIfEnabled(remote, "app.b", sdkId) { installs++ }
            assertEquals(2, installs)
        }
        assertTrue(config.sdkNames.keys.none { config.isEnabled(remote, "app.a", it) })
        config.setEnabled(remote, "app.a", config.GDT, true)
        assertTrue(config.isEnabled(remote, "app.a", config.GDT))
        assertFalse(config.isEnabled(remote, "app.a", config.KW))
    }

    @Test fun remoteReadFailureSkipsInstallation() {
        val disconnected = object : SharedPreferences by FallbackSharedPreferences {
            override fun getString(key: String?, defValue: String?): String? = error("disconnected")
        }
        SdkHookerConfig.installIfEnabled(disconnected, "app.a", SdkHookerConfig.PANGLE) { fail() }
    }
}
