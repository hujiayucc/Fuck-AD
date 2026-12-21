package com.hujiayucc.hook.autoskip

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import android.os.SystemClock
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import com.google.android.material.materialswitch.MaterialSwitch
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
import com.hujiayucc.hook.author.access.AccessLease
import com.hujiayucc.hook.author.access.AccessStores
import com.hujiayucc.hook.author.access.SessionBridge
import com.hujiayucc.hook.author.access.DeviceAccount
import com.hujiayucc.hook.author.access.ModuleAccess
import com.hujiayucc.hook.author.access.DeviceAccess
import com.hujiayucc.hook.author.access.DeviceRenewal
import com.hujiayucc.hook.author.access.SealedSession
import com.hujiayucc.hook.author.access.PrivateSessions
import com.hujiayucc.hook.author.DeviceKey
import com.hujiayucc.hook.author.JwtUtils
import com.hujiayucc.hook.author.JwtUtils.authorization
import com.hujiayucc.hook.author.Auth
import com.hujiayucc.hook.author.Author
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.ui.dashboard.DashboardClient
import com.hujiayucc.hook.ui.dashboard.DashboardHttpException
import com.hujiayucc.hook.ui.dashboard.SessionProvider
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

/** Host-only leases. Nothing is written to the application or a real account. */
internal object AccessFixture {
    fun set(lease: AccessLease) = ReflectionHelpers.setStaticField(DeviceAccess::class.java, "lease", lease)
    @JvmStatic fun sponsor() = set(AccessLease(SystemClock.elapsedRealtime() + 60_000L, true))
    @JvmStatic fun clear() = set(AccessLease())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceAccessHostTest {
    private lateinit var app: Context
    private lateinit var prefs: SealedSession
    private lateinit var backing: SharedPreferences
    private val storageKey = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
    private var savedKeys: Any? = null
    private var savedProvider: Any? = null
    private var oldProcess: String? = null

    @Before fun start() {
        app = RuntimeEnvironment.getApplication()
        oldProcess = Application.getProcessName()
        ShadowApplication.setProcessName(app.packageName)
        ShadowBinder.setCallingUid(Process.myUid())
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
        savedKeys = ReflectionHelpers.getStaticField<Any>(JwtUtils::class.java, "trustedKeys")
        savedProvider = ReflectionHelpers.getStaticField<Any>(DeviceKey::class.java, "keyProvider")
        ReflectionHelpers.setStaticField(JwtUtils::class.java, "trustedKeys", mapOf(signerId to pair.public))
        ReflectionHelpers.setStaticField(DeviceKey::class.java, "keyProvider", { _: Boolean -> device })
        backing = app.getSharedPreferences("private_v4_test", Context.MODE_PRIVATE)
        backing.edit().clear().commit()
        prefs = SealedSession(backing) { storageKey }
        ReflectionHelpers.setStaticField(PrivateSessions::class.java, "current", prefs)
        app.prefsBridge.edit().clear().commit()
        AccessFixture.clear()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    }

    @After fun finish() {
        ReflectionHelpers.setStaticField(PrivateSessions::class.java, "current", null)
        ReflectionHelpers.setStaticField(DeviceKey::class.java, "keyProvider", savedProvider)
        ReflectionHelpers.setStaticField(JwtUtils::class.java, "trustedKeys", savedKeys)
        AccessFixture.clear()
        ShadowBinder.setCallingUid(Process.myUid())
        ShadowApplication.setProcessName(oldProcess)
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
    }

    @Test fun cancellingTheTrialKeepsLoginOpenAndOnlyConfirmationSendsConsent() = driveLogin(recovery = false)

    @Test fun aNewKeyRequiresPasswordAndAnEightDigitRecoveryCode() = driveLogin(recovery = true)

    private fun driveLogin(recovery: Boolean) {
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "backup")
        val attempts = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun awaitDialogState(state: () -> Boolean) {
            repeat(400) {
                main.idle()
                if (state()) return
                Thread.sleep(10)
            }
            fail("Login dialog did not reach expected state. Consent flags: $attempts")
        }

        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            var signedIn = false
            Author(screen, prefs, "test-id", onSessionChanged = { signedIn = true }).use { author ->
                // Intercept before DNS. Test the real request body, response mapping and consent dialog.
                val field = Auth::class.java.getDeclaredField("credentialClient").apply { isAccessible = true }
                val client = field.get(author) as OkHttpClient
                assertFalse(client.followRedirects)
                val fake = client.newBuilder().addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = okio.Buffer()
                    requireNotNull(request.body).writeTo(buffer)
                    val body = JSONObject(buffer.readUtf8())
                    val path = request.url.encodedPath.substringAfter("/v5/authorization/")
                    val result = if (path == "challenge") {
                        val purpose = if (!recovery) "login" else listOf("login", "recovery-send", "recovery-confirm")[requests.size]
                        require(body.getString("purpose") == purpose && body.getString("deviceKey") == DeviceKey.publicKey())
                        JSONObject().put("nonce", "nonce-${requests.size}").put("serverTime", now.toString())
                    } else {
                        require(request.header("X-Device-Nonce") == "nonce-${requests.size}")
                        require(!request.header("X-Device-Proof").isNullOrBlank())
                        require(body.getInt("authContractVersion") == 4 && request.method == "POST")
                        requests.add(path)
                        attempts.add(body.getBoolean("startTrial"))
                        when {
                            recovery && path == "login" -> JSONObject().put("code", 409).put("recoveryRequired", true)
                            recovery && path == "recovery/send" -> JSONObject().put("code", 200)
                            recovery -> {
                                require(body.getString("verifyCode") == "01234567")
                                signed(trial = false, deviceName = body.getString("name"))
                            }
                            attempts.last() -> signed(trial = true, deviceName = body.getString("name"))
                            else -> JSONObject().put("code", 403).put("trialAvailable", true)
                        }
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(result.optInt("code", 200)).message("fixture")
                        .body(result.toString().toResponseBody()).build()
                }.build()
                field.set(author, fake)
                assertSame(fake, field.get(author))
                author.showLogin()
                val login = ShadowDialog.getLatestDialog() as AlertDialog
                login.findViewById<TextView>(AuthorR.id.email)!!.text = "local@example.com"
                login.findViewById<TextView>(AuthorR.id.password)!!.text = "local-test-only"
                val submit = login.findViewById<TextView>(AuthorR.id.submit)!!
                assertTrue(submit.performClick())
                awaitDialogState { ShadowDialog.getLatestDialog() !== login }
                val first = ShadowDialog.getLatestDialog() as AlertDialog
                assertFalse(prefs.contains("token"))
                if (recovery) {
                    val confirm = first.getButton(AlertDialog.BUTTON_POSITIVE)
                    val fieldCode = first.findViewById<TextView>(AuthorR.id.verifyCode)!!
                    fieldCode.text = "1234"
                    assertTrue(confirm.performClick())
                    assertEquals(listOf("login"), requests.toList())
                    assertTrue(first.findViewById<TextView>(AuthorR.id.sendVerifyCode)!!.performClick())
                    awaitDialogState { confirm.isEnabled && requests.size == 2 }
                    assertFalse(prefs.contains("token"))
                    fieldCode.text = "01234567"
                    assertTrue(confirm.performClick())
                    awaitDialogState { signedIn }
                    assertEquals(listOf("login", "recovery/send", "recovery/confirm"), requests.toList())
                    assertEquals(List(3) { false }, attempts.toList())
                } else {
                    assertTrue(first.getButton(AlertDialog.BUTTON_NEGATIVE).performClick())
                    main.idle()
                    assertFalse(first.isShowing)
                    assertTrue(login.isShowing && submit.isEnabled)
                    assertEquals(listOf(false), attempts.toList())
                    assertTrue(submit.performClick())
                    awaitDialogState { ShadowDialog.getLatestDialog() !== first }
                    val second = ShadowDialog.getLatestDialog() as AlertDialog
                    assertEquals(listOf(false, false), attempts.toList())
                    assertTrue(second.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
                    awaitDialogState { signedIn }
                    assertEquals(listOf(false, false, true), attempts.toList())
                    assertEquals(List(3) { "login" }, requests.toList())
                }
                assertFalse(login.isShowing)
                val lease = DeviceAccess.verify(prefs)
                assertTrue(lease.valid(SystemClock.elapsedRealtime()))
                assertEquals(recovery, lease.sponsor)
            }
        }
    }

    @Test fun localRejectionCanOnlyRevokeTheCurrentCredential() {
        val token = signIn()
        SessionBridge.revoke(app, "older")
        assertEquals(token, prefs.getString("token", null))
        SessionBridge.revoke(app, prefs.getString("sessionId", null)!!)
        assertFalse(prefs.contains("token"))
    }

    @Test fun unbindingRespectsQuotaAndRevokesOnlyTheCurrentDevice() {
        signIn()
        val session = prefs.getString("sessionId", null)!!
        val client = object : DashboardClient {
            override val token = session
            var remaining = 0
            override fun request(method: String, path: String, body: JSONObject?, authenticated: Boolean,
                                 headers: Map<String, String>): JSONObject {
                assertEquals("POST", method)
                assertEquals("/v5/account/unbind", path)
                assertTrue(authenticated)
                assertEquals("selected", body?.getString("deviceId"))
                if (remaining == 0) throw DashboardHttpException(409, JSONObject().put("unbindRemaining", 0))
                return JSONObject().put("ok", true).put("unbindRemaining", --remaining)
            }
        }
        val device = JSONObject().put("id", "selected").put("current", true)
        val quota = DeviceAccount.Quota(2, 3)
        val denied = DeviceAccount.unbind(app, client, device, quota)
        assertFalse(denied.removed)
        assertFalse(denied.quota.available)
        assertEquals(session, prefs.getString("sessionId", null))
        client.remaining = 2
        val other = DeviceAccount.unbind(app, client, device.put("current", false), quota)
        assertTrue(other.removed)
        assertEquals(1, other.quota.remaining)
        assertEquals(session, prefs.getString("sessionId", null))
        val removed = DeviceAccount.unbind(app, client, device.put("current", true), other.quota)
        assertTrue(removed.removed)
        assertFalse(removed.quota.available)
        assertFalse(prefs.contains("token"))
    }

    @Test fun moduleDisconnectCancelsQueuedWorkAndLeavesTheHostRunning() {
        signIn()
        val shared = app.getSharedPreferences("module-bind", Context.MODE_PRIVATE)
        PrivateSessions.publishTo(shared, prefs.all, true)
        var calls = 0
        try {
            ModuleAccess.bind(shared)
            assertTrue(ModuleAccess.isAuthorized())
            val queued = ModuleAccess.guarded { calls++ }
            queued()
            assertEquals(1, calls)
            ModuleAccess.bind(null)
            assertFalse(ModuleAccess.isAuthorized())
            ModuleAccess.bind(shared)
            queued()
            assertEquals(1, calls)
            assertTrue(ModuleAccess.isAuthorized())
            PrivateSessions.publishTo(shared, prefs.all, false)
            assertFalse(ModuleAccess.isAuthorized())
        } finally {
            ModuleAccess.bind(null)
        }
    }

    @Test fun lockedImportExplainsAccessAndCancelLeavesExportAvailable() {
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "backup")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val views = screen.window.decorView.allViews.filterIsInstance<TextView>().toList()
            val export = views.single { it.text.toString() == screen.getString(R.string.skip_extra_backup_export) }
            val title = screen.getString(R.string.skip_extra_backup_review_import)
            val importButton = views.single { it.text.toString() == screen.getString(AuthorR.string.access_locked_format, title) }
            assertTrue(importButton.performClick())
            val prompt = ShadowDialog.getLatestDialog()
            assertTrue(prompt.isShowing)
            prompt.cancel()
            assertFalse(prompt.isShowing)
            assertTrue(export.isEnabled && export.isClickable)
            assertFalse(screen.isFinishing)
        }
    }

    @Test fun lockedToggleRestoresItsOriginalValueAndAllowsTurningOff() {
        app.prefsBridge.edit().putBoolean("autoSkipUseRootInput",true).commit()
        Robolectric.buildActivity(AutoSkipRulesActivity::class.java).use { controller ->
            val screen = controller.setup().get()
            val toggle = screen.findViewById<MaterialSwitch>(R.id.root_switch)
            assertNotNull(toggle.thumbIconDrawable)
            assertTrue(toggle.isChecked)
            toggle.performClick()
            assertFalse(toggle.isChecked)
            assertFalse(AutoSkipSettings.useRootInput(app))
            toggle.performClick()
            assertFalse(toggle.isChecked)
            assertFalse(AutoSkipSettings.useRootInput(app))
            val prompt = ShadowDialog.getLatestDialog()
            assertTrue(prompt.isShowing)
            prompt.cancel()
        }
    }

    @Test fun anonymousUsersCanBrowseAndExportButCannotChangeOrRestoreRules() {
        val provider = Robolectric.setupContentProvider(SessionProvider::class.java)
        val repo = AutoSkipRuleRepository(app)
        assertTrue(repo.rules().isNotEmpty())
        assertTrue(repo.executableRules("com.example.sample", null).isEmpty())
        assertThrows(IllegalStateException::class.java) { repo.addSource("https://example.invalid/feed") }
        assertThrows(IllegalStateException::class.java) { repo.prepareNew("https://example.invalid/feed") }
        assertThrows(IllegalStateException::class.java) { repo.importLocalRules("[]") }
        assertThrows(IllegalStateException::class.java) { repo.setSourceEnabled("id", true) }
        assertThrows(IllegalStateException::class.java) { repo.rollback("id", 1) }
        assertThrows(IllegalStateException::class.java) { AutoSkipSettings.setRuleEnabled(app, "r", true) }
        val vault = ConfigVault(app)
        val exported = vault.export()
        assertThrows(IllegalStateException::class.java) {
            vault.restore(PortableConfig(JSONObject(exported)), sha256(exported))
        }
        assertEquals(exported, vault.export())
        val expected = android.os.Bundle().apply { putString("expected", sha256("{}")) }
        assertThrows(IllegalStateException::class.java) { provider.call("sdkConfig", "{}", expected) }
        assertFalse(vault.hasPrevious())
    }

    @Test fun expiryRevokesRuntimeWithoutDeletingPreferencesAndAlwaysAllowsDisabling() {
        AutoSkipSettings.setEnabled(app, true)
        AutoSkipSettings.setUseRootInput(app, true)
        AutoSkipSettings.setUseShizukuInput(app, true)
        assertFalse(AutoSkipSettings.isEnabled(app))
        assertFalse(AutoSkipSettings.useRootInput(app))
        assertFalse(AutoSkipSettings.useShizukuInput(app))
        val trial = signIn(trial = true)
        assertTrue(DeviceAccess.allowed)
        assertFalse(DeviceAccess.paid)
        AutoSkipSettings.setEnabled(app, true)
        AutoSkipSettings.setUseRootInput(app, true)
        AutoSkipSettings.setDaemonKeepAliveEnabled(app, true)
        assertTrue(AutoSkipSettings.runtimeConfig(app).enabled)
        assertTrue(AutoSkipDaemonManager.writeConfig(app))
        fun config() = JSONObject(AutoSkipDaemonManager.configFile(app).readText())
        assertFalse(config().getBoolean("enabled"))
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        fun grant() = JSONObject(AutoSkipDaemonManager.grantFile(app).readText())
        assertTrue(AutoSkipDaemonManager.publishGrant(app))
        assertFalse(config().getBoolean("runAuthorized"))
        assertTrue(config().getBoolean("active"))
        assertTrue(grant().getBoolean("authorized"))
        assertFalse(grant().toString().contains(trial))
        assertTrue(grant().getLong("authorizedUntil") > System.currentTimeMillis() / 1000)
        assertFalse(config().toString().contains(trial))
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        assertFalse(DeviceAccess.allowed)
        assertFalse(AutoSkipSettings.runtimeConfig(app).enabled)
        assertTrue(AutoSkipSettings.isEnabled(app))
        assertTrue(AutoSkipSettings.useRootInput(app))
        assertTrue(AutoSkipDaemonManager.publishGrant(app))
        assertTrue(config().getBoolean("requested"))
        assertFalse(config().getBoolean("runAuthorized"))
        assertFalse(grant().getBoolean("authorized"))
        assertFalse(AutoSkipDaemonManager.installOrUpdate(app).success)
        AutoSkipSettings.setEnabled(app, false)
        AutoSkipSettings.setUseRootInput(app, false)
        assertFalse(AutoSkipSettings.isEnabled(app))
        assertFalse(AutoSkipSettings.useRootInput(app))
        signIn()
        assertTrue(AutoSkipDaemonManager.publishGrant(app))
        assertTrue(grant().getBoolean("authorized"))
    }

    @Test fun providerSharesOnlyDeadlineAndTierAndRejectsOtherUids() {
        val provider = Robolectric.setupContentProvider(SessionProvider::class.java)
        val token = signIn()
        val bundle = provider.call("access", null, null)
        assertEquals(setOf("until", "paid"), bundle.keySet())
        assertTrue(bundle.getBoolean("paid"))
        assertEquals(7 * 86_400_000L, bundle.getLong("until") - SystemClock.elapsedRealtime())
        ShadowBinder.setCallingUid(Process.myUid() + 1)
        assertThrows(IllegalStateException::class.java) { provider.call("access", null, null) }
        assertThrows(IllegalStateException::class.java) { provider.call("revoke", token, null) }
        ShadowBinder.setCallingUid(Process.myUid())
        provider.call("revoke", "older", null)
        assertEquals(token, prefs.getString("token", null))
        provider.call("revoke", prefs.getString("sessionId",null), null)
        assertFalse(prefs.contains("token"))
        assertFalse(DeviceAccess.verify(prefs).sponsor)
    }

    @Test fun logoutCleanupCanReceiveAnInFlightSessionRejection() {
        val token = signIn()
        var completed = false
        Author.clearSession(prefs) {
            val report = java.util.concurrent.FutureTask { Author.clearIfCurrent(prefs, token) }
            Thread(report, "cloud-rejection-test").start()
            completed = !report.get(3, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertTrue(completed)
        assertFalse(prefs.contains("token"))
    }

    @Test fun paidRenewalReplacesOnlyTheVerifiedCurrentSession() {
        val token = signIn()
        val next = signed(false)
        assertTrue(renew(token) { next })
        assertEquals(next.getString("token"), prefs.getString("token", null))
        assertTrue(DeviceAccess.verify(prefs).sponsor)
        val current = prefs.getString("token", null)!!
        assertFalse(renew(current) { signed(true).put("entitlement", "paid") })
        assertEquals(current, prefs.getString("token", null))
        assertFalse(renew(current) {
            Author.clearIfCurrent(prefs, current)
            signed(false)
        })
        assertFalse(prefs.contains("token"))
    }

    @Test fun temporaryFailuresNeverExtendOrClearALeaseButExplicitDenialRevokesIt() {
        val token = signIn()
        val grant = DeviceAccess.verify(prefs)
        ShadowSystemClock.advanceBy(Duration.ofDays(3))
        assertFalse(renew(token) { throw IOException() })
        assertFalse(renew(token) { throw DashboardHttpException(401, JSONObject(), fromServer = false) })
        assertFalse(renew(token) { throw DashboardHttpException(503, JSONObject()) })
        assertFalse(renew(token) { throw DashboardHttpException(401, JSONObject()) })
        assertFalse(renew(token) { throw DashboardHttpException(403, JSONObject()) })
        assertEquals(token, prefs.getString("token", null))
        assertTrue(renew(token) { throw DashboardHttpException(404, JSONObject()) })
        assertEquals(grant, DeviceAccess.verify(prefs))
        prefs.edit().putLong("expiresAtEpochSeconds", Long.MAX_VALUE).commit()
        ShadowSystemClock.advanceBy(Duration.ofDays(4))
        assertFalse(DeviceAccess.allowed)
        assertEquals(AccessLease(), DeviceAccess.verify(prefs))
        assertTrue(renew(token) { throw DashboardHttpException(403, JSONObject().put("sessionInvalid", true)) })
        assertFalse(prefs.contains("token"))
    }

    @Test fun revocationOfAnOlderLoginCannotClearANewerSession() {
        val old = signIn()
        var current = ""
        assertTrue(renew(old) {
            current = signIn(trial = true)
            throw DashboardHttpException(401, JSONObject().put("sessionInvalid", true))
        })
        assertEquals(current, prefs.getString("token", null))
        assertTrue(renew(current) { throw DashboardHttpException(401, JSONObject().put("sessionInvalid", true)) })
        assertFalse(prefs.contains("token"))
    }

    @Test fun dailyRefreshAndCloudAreDeniedBeforeAnyNetworkIo() {
        val repo = AutoSkipRuleRepository(app)
        AccessFixture.sponsor()
        repo.addSource("https://example.invalid/never-contact")
        val id = repo.sources().last().id
        app.featurePrefs().edit().putBoolean("auto:$id", true).putBoolean("cloud", true).commit()
        AccessFixture.clear()
        val maintenance = java.util.concurrent.FutureTask { SubscriptionJobs.run(app) }
        Thread(maintenance, "maintenance-test").start()
        assertFalse(maintenance.get(20, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(app.featurePrefs().contains("checked:$id"))
        val token = signIn(trial = true)
        val vault = CloudVault(app, token, FakeApi(token) { error("Trial must not call the sync endpoint") })
        val error = assertThrows(DashboardHttpException::class.java) { vault.automatic() }
        assertEquals(403, error.status)
        val password = "test-password".toCharArray()
        assertThrows(DashboardHttpException::class.java) { vault.preview(password) }
        assertTrue(password.all { it == '\u0000' })
    }

    @Test fun encryptedSessionIsAtomicCannotBeTransplantedAndNeverPublishesApiCredentials() {
        val refresh = signIn()
        val access = prefs.getString("accessToken",null)!!
        val raw = backing.getString("record", null)!!
        assertFalse(backing.contains("token"))
        assertFalse(raw.contains(refresh) || raw.contains(access) || raw.contains("local@example.com"))
        val reopened = SealedSession(backing) { storageKey }
        assertEquals(refresh, reopened.getString("token", null))
        val otherKey = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        val restored = SealedSession(backing) { otherKey }
        assertFalse(restored.contains("token"))
        assertTrue(restored.initialized)
        val provider = Robolectric.setupContentProvider(SessionProvider::class.java)
        val handle = provider.call("session", null, null).getString("token")!!
        assertNotEquals(refresh, handle)
        assertNotEquals(access, handle)
        assertEquals(access, provider.call("proofGrant", handle, null).getString("accessToken"))
        assertTrue(provider.call("proofGrant", "stale", null).isEmpty)
        val projection = app.getSharedPreferences("module-test", Context.MODE_PRIVATE)
        projection.edit().putString("token", refresh).putString("email","malformed").putBoolean("enabled",true).commit()
        PrivateSessions.publishTo(projection, prefs.all, true)
        assertEquals(setOf("license", "trustedServerTimeEpochSeconds", "elapsedRealtimeAtLoginMillis",
            "bootTimeEstimateAtLoginMillis","enabled"),projection.all.keys)
        assertEquals(JwtUtils.Status.AUTHORIZED, projection.authorization().status)
        assertFalse(projection.all.values.any { it == access || it == refresh })
        PrivateSessions.publishTo(projection, prefs.all, false)
        assertEquals(setOf("enabled"),projection.all.keys)
        assertFalse(projection.authorization().status == JwtUtils.Status.AUTHORIZED)
    }

    @Test fun deviceKeyLossAndWrongBindingCannotActivateOfflineOrSendRefresh() {
        val token = signIn()
        ReflectionHelpers.setStaticField(DeviceKey::class.java, "keyProvider", { _: Boolean -> null })
        assertFalse(DeviceAccess.verify(prefs).sponsor)
        assertFalse(renew(token) { error("Missing key must prevent networking") })
        assertTrue(prefs.contains("token"))
    }

    @Test fun oldAccessRejectionCannotEraseAConcurrentRotation() {
        val refresh = signIn()
        val handle = prefs.getString("sessionId",null)!!
        val access = prefs.getString("accessToken",null)!!
        assertTrue(renew(refresh) { signed(false) })
        assertEquals(handle,prefs.getString("sessionId",null))
        SessionBridge.revoke(app, handle, access)
        assertTrue(prefs.contains("token"))
        SessionBridge.revoke(app, handle, prefs.getString("accessToken", null))
        assertFalse(prefs.contains("token"))
    }

    @Test fun legacyMigrationChecksLocalIdentityAndAvoidsUnnecessaryHardwareProbes() {
        assertTrue(PrivateSessions.sameDevice("android-id", "android-id") { error("Unexpected hardware lookup") })
        assertTrue(PrivateSessions.sameDevice("serial", "android-id") { "serial" })
        assertFalse(PrivateSessions.sameDevice("other", "android-id") { "serial" })
        assertFalse(PrivateSessions.sameDevice("", "") { "" })
    }

    @Test fun freshSharedAnchorsCannotReviveAnExpiredModuleLicense() {
        signIn(trial = true)
        val shared = app.getSharedPreferences("expired-module-test", Context.MODE_PRIVATE)
        PrivateSessions.publishTo(shared, prefs.all, true)
        assertEquals(JwtUtils.Status.AUTHORIZED, shared.authorization().status)
        // The host JVM wall clock does not follow Robolectric's simulated elapsed clock.
        // Supply a genuine but expired trial and reset only the mutable receipt times.
        val issued = now.minusSeconds(7200)
        val expired = signed(trial = true, issuedAt = issued)
        shared.edit().putString("license", expired.getString("license"))
            .putLong("trustedServerTimeEpochSeconds", issued.epochSecond)
            .putLong("elapsedRealtimeAtLoginMillis", SystemClock.elapsedRealtime())
            .putLong("bootTimeEstimateAtLoginMillis", JwtUtils.currentBootTimeEstimateMillis()).commit()
        assertEquals(JwtUtils.Status.EXPIRED, shared.authorization().status)
    }

    @Test fun legacyMigrationKeepsOriginalDeadlineAndCannotEnrollOrReappearAfterLogout() {
        val original = app.prefsBridge
        val stores = AccessStores(original, Data.legacyLocal(app))
        val claims = JSONObject().put("aud","author").put("authVersion",2).put("jti",UUID.randomUUID().toString())
            .put("sub","local@example.com").put("name","test").put("id","test-id")
            .put("iat",now.epochSecond).put("exp",now.epochSecond + 30 * 86400L)
            .put("trial",false).put("entitlement","paid")
        original.edit().putString("token",jwt(claims)).putString("name","test").putString("id","test-id")
            .putString("email","local@example.com").putString("entitlement","paid")
            .putString("pubKey","untrusted-legacy-value")
            .putLong("trustedServerTimeEpochSeconds",now.epochSecond)
            .putLong("elapsedRealtimeAtLoginMillis",SystemClock.elapsedRealtime())
            .putLong("bootTimeEstimateAtLoginMillis",JwtUtils.currentBootTimeEstimateMillis()).commit()
        android.provider.Settings.Secure.putString(app.contentResolver, "android_id", "test-id")
        ReflectionHelpers.setStaticField(JwtUtils::class.java, "trustedKeys", emptyMap<String, Any>())
        PrivateSessions.migrate(app, prefs, stores)
        PrivateSessions.project(stores, prefs, false)
        assertFalse(original.contains("token"))
        assertFalse(prefs.initialized)
        assertFalse(prefs.contains("token"))
        val staged = requireNotNull(backing.getString("pendingLocal", null))
        assertFalse(staged.contains("local@example.com"))
        val copied = app.getSharedPreferences("pending-copy", Context.MODE_PRIVATE)
        copied.edit().putString("record", staged).commit()
        assertFalse(SealedSession(copied) { storageKey }.contains("token"))
        ReflectionHelpers.setStaticField(JwtUtils::class.java, "trustedKeys", mapOf(signerId to pair.public))
        ShadowSystemClock.advanceBy(Duration.ofDays(3))
        PrivateSessions.migrate(app, prefs, stores)
        assertTrue(DeviceAccess.verify(prefs).sponsor)
        assertFalse(backing.contains("pendingLocal"))
        assertEquals(4 * 86400L, prefs.authorization().remainingSeconds)
        assertFalse(prefs.contains("sessionId"))
        assertTrue(DeviceRenewal.refresh(app))
        Author.clearSession(prefs) {}
        PrivateSessions.migrate(app, prefs, stores)
        assertFalse(prefs.contains("token"))
        PrivateSessions.project(stores, prefs, false)
        assertFalse(original.contains("token"))
    }

    private fun renew(token: String, result: () -> JSONObject) =
        DeviceRenewal.renew(prefs, token, FakeApi(token, result)) { true }

    private class FakeApi(override val token: String, val answer: () -> JSONObject) : DashboardClient {
        override fun request(method: String, path: String, body: JSONObject?, authenticated: Boolean,
                             headers: Map<String,String>): JSONObject {
            assertEquals("POST", method)
            assertEquals("/v5/authorization/refresh", path)
            assertTrue(authenticated)
            return answer()
        }
    }

    private fun signIn(trial: Boolean = false): String {
        val response = signed(trial)
        assertTrue(Author.acceptSession(prefs, response, "local@example.com", "test", "test-id"))
        AccessFixture.set(DeviceAccess.verify(prefs))
        return response.getString("token")
    }

    private val now = Instant.ofEpochSecond(System.currentTimeMillis() / 1000L)

    private fun jwt(claims: JSONObject): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun encode(value: JSONObject) = encoder.encodeToString(value.toString().toByteArray())
        val header = JSONObject().put("alg", "RS256")
        if (claims.getInt("authVersion") == 4) header.put("typ", "fkad-device+jwt").put("kid", signerId)
        val data = encode(header) + "." + encode(claims)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(data.toByteArray())
            encoder.encodeToString(sign())
        }
        return "$data.$signature"
    }

    private fun signed(trial: Boolean, deviceName: String = "test", issuedAt: Instant = now): JSONObject {
        val entitlement = if (trial) "trial" else "paid"
        val binding = "test-binding"
        fun issue(audience: String, lifetime: Long): String {
            val claims = JSONObject().put("aud",audience).put("authVersion",4).put("iss","fkad")
                .put("jti",UUID.randomUUID().toString()).put("binding",binding)
                .put("jkt",DeviceKey.currentThumbprint())
                .put("iat", issuedAt.epochSecond)
                .put("exp", issuedAt.epochSecond + if (trial) minOf(lifetime, 3600L) else lifetime)
                .put("trial",trial).put("entitlement",entitlement)
            if (audience == "fkad-local") claims.put("sub","device:$binding")
            else claims.put("sub","local@example.com").put("name",deviceName).put("id","test-id")
            return jwt(claims)
        }
        return JSONObject().put("token", issue("fkad-refresh", 30 * 86400L)).put("serverTime", issuedAt.toString())
            .put("accessToken",issue("fkad-access",1800L)).put("license",issue("fkad-local",7*86400L))
            .put("entitlement",entitlement)
    }

    private companion object {
        val pair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
        val device by lazy { KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair() }
        val signerId get() = java.security.MessageDigest.getInstance("SHA-256").digest(pair.public.encoded)
            .joinToString("") { "%02x".format(it) }
    }
}
