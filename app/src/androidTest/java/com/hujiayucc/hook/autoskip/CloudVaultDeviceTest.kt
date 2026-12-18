package com.hujiayucc.hook.autoskip

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hujiayucc.hook.ui.dashboard.DashboardClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID

/** Runs only under a fresh verification UID. Never touches a user's cloud account or keys. */
@RunWith(AndroidJUnit4::class)
class CloudVaultDeviceTest {
    private class LocalAccount : DashboardClient {
        override var token = UUID.randomUUID().toString()
        var version = 0L
        var ciphertext: String? = null
        override fun request(
            method: String, path: String, body: JSONObject?, authenticated: Boolean, headers: Map<String, String>
        ): JSONObject {
            check(authenticated && headers.isEmpty())
            return when ("$method $path") {
                "GET /v5/account" -> JSONObject().put("paid", true).put("email", "test@example.invalid")
                "GET /v5/sync" -> JSONObject().put("version", version)
                    .put("ciphertext", ciphertext ?: JSONObject.NULL)
                "PUT /v5/sync" -> {
                    check(requireNotNull(body).getLong("version") == version)
                    ciphertext = body.getString("ciphertext")
                    JSONObject().put("version", ++version)
                }
                "DELETE /v5/sync?version=$version" -> {
                    ciphertext = null
                    JSONObject().put("version", ++version)
                }
                else -> error("Unexpected request")
            }
        }
    }

    @Test fun keystoreProtectsConfigAcrossReloadAndDeletion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.hujiayucc.hook.verification")
        val prefs = context.featurePrefs()
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "fkad-config-wrap-v1"
        val feature = "protected:local.example"
        check(!keys.containsAlias(alias) && !prefs.contains("cloudKey") && !prefs.contains(feature))
        val api = LocalAccount()
        fun session() = CloudVault(context, api.token, api)
        val password = UUID.randomUUID().toString().toCharArray()
        val first = session()
        // Only the isolated verification app gets this in-memory, short-lived test grant.
        val lease = com.hujiayucc.hook.author.access.DeviceAccess::class.java.getDeclaredField("lease").apply { isAccessible = true }
        val oldLease = lease.get(null)
        try {
            lease.set(null, com.hujiayucc.hook.author.access.AccessLease(android.os.SystemClock.elapsedRealtime() + 60_000L, true))
            val preview = first.preview(password)
            assertTrue(password.all { it == '\u0000' })
            assertNull(preview.remote)
            preview.apply(true)
            val original = requireNotNull(api.ciphertext)
            assertEquals(1L, api.version)
            assertTrue(keys.containsAlias(alias))
            assertNull(keys.getKey(alias, null).encoded)
            assertTrue(prefs.getBoolean("cloud", false))
            assertFalse(original.contains("autoSkipEnabledPackages"))
            check(prefs.edit().putBoolean(feature, true).commit())
            session().automatic()
            assertEquals(2L, api.version)
            assertNotEquals(original, api.ciphertext)
            assertFalse(requireNotNull(api.ciphertext).contains(feature))
            api.ciphertext = original
            api.version++
            session().automatic()
            assertFalse(prefs.contains(feature))
            assertEquals(3L, prefs.getLong("cloudVersion", -1))
            val pending = session().deletion()
            pending()
            assertNull(api.ciphertext)
            assertFalse(prefs.contains("cloudKey"))
            assertFalse(keys.containsAlias(alias))
        } finally {
            lease.set(null, oldLease)
            first.disable()
            check(prefs.edit().remove(feature).commit())
        }
    }
}
