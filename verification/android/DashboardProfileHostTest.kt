package com.hujiayucc.hook.ui.dashboard

import android.app.Application
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.graphics.ColorUtils
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.AccessLease
import com.hujiayucc.hook.autoskip.AccessFixture
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.ui.activity.MainActivity
import com.hujiayucc.hook.ui.activity.RecentTaskController
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class DashboardProfileHostTest {
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var host: MainActivity
    private lateinit var panels: DashboardPanels
    private lateinit var content: LinearLayout
    private val next = UpdateVersion("3.0.9-beta2", BuildConfig.VERSION_CODE + 1L)

    @Before fun start() {
        controller = Robolectric.buildActivity(MainActivity::class.java)
        host = controller.get()
        shadowOf(host).setIsTaskRoot(true)
        val time = System.currentTimeMillis()
        val editor = DashboardSettings.preferences(host).edit().putBoolean("onboarding_seen", true)
        for (channel in listOf("stable", "beta")) {
            editor.putInt("release_${channel}_local_version_code", BuildConfig.VERSION_CODE)
                .putLong("release_${channel}_last_success_at", time)
                .putLong("release_${channel}_last_attempt_at", time)
        }
        editor.putLong("release_beta_latest_version_code", next.code)
            .putString("release_beta_latest_version_name", next.name).commit()
        // AndroidX's default factory may retain the first Robolectric Application across tests.
        val factory = ViewModelProvider.AndroidViewModelFactory(host.application)
        ViewModelProvider(host, factory)[DashboardUpdateChecker::class.java]
        controller.setup()
        panels = DashboardPanels(host, DashboardOnline(host, DashboardApi(host)))
        content = host.dashboardColumn()
    }

    @After fun stop() {
        panels.dismissProfilePanel()
        controller.close()
        AccessFixture.clear()
    }

    private fun render(signedIn: Boolean = true, unread: Int = 0, online: Boolean = true) {
        panels.renderAccount(content, signedIn, unread, online)
    }

    private fun View.labels() = allViews.filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }
        .map { it.text.toString() }.toList()

    private fun View.row(label: Int) = allViews.filterIsInstance<ProfileRow>()
        .single { host.getString(label) in it.labels() }

    private fun open(label: Int): AlertDialog {
        assertTrue(content.row(label).performClick())
        return (ShadowDialog.getLatestDialog() as AlertDialog).also { assertTrue(it.isShowing) }
    }

    private val AlertDialog.root get() = requireNotNull(window).decorView

    private fun setting(label: Int): AlertDialog {
        val settings = open(R.string.dashboard_settings)
        assertTrue(settings.root.row(label).performClick())
        assertFalse(settings.isShowing)
        return (ShadowDialog.getLatestDialog() as AlertDialog).also { assertTrue(it.isShowing) }
    }

    private fun AlertDialog.toggle(label: Int) = root.allViews.filterIsInstance<MaterialSwitch>()
        .single { it.text == host.getString(label) }

    @Test fun toolbarKeepsOnlyQuickActionsAndRulesRemainAccessible() {
        val menu = PopupMenu(host, content).menu
        assertTrue(host.onCreateOptionsMenu(menu))
        assertEquals(listOf(R.id.menu_minimize, R.id.menu_join_qq_group, R.id.menu_sdk),
            (0 until menu.size()).map { menu.getItem(it).itemId })
        panels.renderRules(content, null)
        assertTrue(content.row(R.string.auto_skip_rules).isClickable)
    }

    @Test fun debugOptionsReuseExistingValuesAndPersistIndependently() {
        host.prefsBridge.edit().putBoolean("clickInfo", true).putBoolean("stackTrack", false)
            .putBoolean("errorLog", false).commit()
        render(signedIn = false, online = false)
        val logs = setting(R.string.dashboard_debug_logs)
        assertTrue(logs.toggle(R.string.menu_click_info).isChecked)
        assertFalse(logs.toggle(R.string.menu_stack_track).isChecked)
        logs.toggle(R.string.menu_click_info).performClick()
        logs.toggle(R.string.menu_stack_track).performClick()
        assertFalse(host.prefsBridge.getBoolean("clickInfo", true))
        assertTrue(host.prefsBridge.getBoolean("stackTrack", false))
        assertFalse(host.prefsBridge.getBoolean("errorLog", true))
        logs.toggle(R.string.error_log).performClick()
        logs.dismiss()
        assertTrue(setting(R.string.dashboard_debug_logs).toggle(R.string.error_log).isChecked)
    }

    @Test fun recentsVisibilityLivesUnderPrivacyAndUsesTaskController() {
        render(signedIn = false)
        val original = RecentTaskController.isHideFromRecentsEnabled(host)
        val privacy = setting(R.string.dashboard_privacy)
        assertEquals(original, privacy.toggle(R.string.menu_hide_from_recents).isChecked)
        privacy.toggle(R.string.menu_hide_from_recents).performClick()
        assertEquals(!original, RecentTaskController.isHideFromRecentsEnabled(host))
        privacy.dismiss()
        setting(R.string.dashboard_privacy).toggle(R.string.menu_hide_from_recents).performClick()
        assertEquals(original, RecentTaskController.isHideFromRecentsEnabled(host))
    }

    @Test fun languagePickerReadsLegacySelectionAndResetsToSystem() {
        render(signedIn = false)
        host.prefsBridge.edit().putString("language", "zh-TW").commit()
        val dialog = setting(R.string.languages_settings)
        val choices = dialog.listView
        assertEquals(4, choices.count)
        assertEquals(3, choices.checkedItemPosition)
        choices.performItemClick(null, 0, choices.getItemIdAtPosition(0))
        assertFalse(dialog.isShowing)
        assertEquals("system", host.prefsBridge.getString("language", null))
    }

    @Test fun fiveEntriesAndUnreadBadgeFollowAccountState() {
        AccessFixture.sponsor()
        render(unread = 140)
        assertEquals(3, content.childCount)
        assertEquals(5, content.allViews.filterIsInstance<ProfileRow>().count())
        assertTrue(content.labels().contains(host.getString(AuthorR.string.dashboard_account_paid)))
        assertTrue(content.row(R.string.dashboard_messages).labels().contains("99+"))
        assertTrue(content.row(R.string.dashboard_requests).isClickable)
        assertTrue(content.row(AuthorR.string.dashboard_account_status).isClickable)
        assertTrue(BuildConfig.VERSION_NAME in content.row(R.string.dashboard_updates).labels())
        assertFalse(host.getString(AuthorR.string.dashboard_signout) in content.labels())
        render(unread = 3)
        assertTrue("3" in content.row(R.string.dashboard_messages).labels())
        render()
        assertEquals(listOf(host.getString(R.string.dashboard_messages)), content.row(R.string.dashboard_messages).labels())
        AccessFixture.set(AccessLease(SystemClock.elapsedRealtime() + 60_000))
        render()
        assertTrue(host.getString(AuthorR.string.access_trial) in content.labels())
        AccessFixture.clear()
        render()
        assertTrue(content.row(AuthorR.string.dashboard_signin).isClickable)
        assertTrue(content.row(AuthorR.string.dashboard_account_status).isClickable)
        render(signedIn = false)
        assertTrue(content.row(AuthorR.string.access_login).isClickable)
        assertFalse(host.getString(R.string.dashboard_messages) in content.labels())
        assertFalse(host.getString(R.string.dashboard_requests) in content.labels())
        val settings = open(R.string.dashboard_settings)
        assertFalse(host.getString(AuthorR.string.dashboard_signout) in settings.root.labels())
        settings.cancel()
    }

    @Test fun offlineSettingsKeepLocalActionsAndConfirmSignOut() {
        AccessFixture.sponsor()
        render(online = false)
        assertFalse(host.getString(R.string.dashboard_messages) in content.labels())
        assertTrue(host.getString(R.string.dashboard_service_unavailable) in content.labels())
        var signs = 0
        val signOut: () -> Unit = { signs++ }
        ReflectionHelpers.setField(panels, "signOut", signOut)
        val settings = open(R.string.dashboard_settings)
        assertTrue(settings.root.allViews.any { it is ScrollView })
        for (id in listOf(R.string.dashboard_backup, R.string.dashboard_appearance, R.string.dashboard_privacy,
            R.string.dashboard_health, R.string.dashboard_visibility, R.string.dashboard_onboarding_title)) {
            assertTrue(settings.root.row(id).isClickable)
        }
        settings.root.row(AuthorR.string.dashboard_signout).performClick()
        assertFalse(settings.isShowing)
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(host.getString(R.string.dashboard_signout_confirm) in confirm.root.labels())
        confirm.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(confirm.isShowing)
        assertEquals(0, signs)
        open(R.string.dashboard_settings).root.row(AuthorR.string.dashboard_signout).performClick()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, signs)
    }

    @Test fun updatePanelTracksConnectivityAndChannel() {
        AccessFixture.sponsor()
        render()
        val activityRoot = host.window.decorView
        assertNull(activityRoot.row(R.string.dashboard_updates).subtitle.compoundDrawablesRelative[2])
        val dialog = open(R.string.dashboard_updates)
        val check = dialog.root.row(R.string.dashboard_check_update)
        assertTrue(check.isEnabled)
        render(online = false)
        assertFalse(check.isEnabled)
        render()
        assertTrue(check.isEnabled)
        dialog.root.row(R.string.dashboard_channel).performClick()
        assertFalse(dialog.isShowing)
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        list.performItemClick(null, 1, list.getItemIdAtPosition(1))
        assertEquals("beta", DashboardSettings.channel(host))
        assertEquals(next, ViewModelProvider(host)[DashboardUpdateChecker::class.java].state.value?.available)
        assertFalse(host.isFinishing)
        assertTrue(host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        assertNotNull(activityRoot.row(R.string.dashboard_updates).subtitle.compoundDrawablesRelative[2])
        val reopened = open(R.string.dashboard_updates)
        assertTrue(host.getString(R.string.dashboard_channel_beta) in reopened.root.labels())
        reopened.cancel()
        assertFalse(reopened.isShowing)
    }

    @Test fun dotAndOpenPanelTrackResultsWithoutChangingTheInstalledVersion() {
        render(signedIn = false)
        val dialog = open(R.string.dashboard_updates)
        val subtitle = content.row(R.string.dashboard_updates).subtitle
        val latest = host.getString(R.string.dashboard_latest_version, next.name, next.code)
        assertNull(subtitle.compoundDrawablesRelative[2])
        assertFalse(latest in dialog.root.labels())
        panels.showUpdate(next)
        assertTrue(latest in dialog.root.labels())
        assertEquals(BuildConfig.VERSION_NAME, subtitle.text.toString())
        assertTrue(subtitle.contentDescription.contains(next.name))
        dialog.cancel()
        render(signedIn = false)
        assertNotNull(content.row(R.string.dashboard_updates).subtitle.compoundDrawablesRelative[2])
        val reopened = open(R.string.dashboard_updates)
        assertTrue(latest in reopened.root.labels())
        panels.showUpdate(null)
        assertFalse(latest in reopened.root.labels())
        assertNull(content.row(R.string.dashboard_updates).subtitle.compoundDrawablesRelative[2])
        assertNull(content.row(R.string.dashboard_updates).subtitle.contentDescription)
    }

    @Test fun channelAndDotSurviveActivityRecreationWithoutOpeningAnUpdateDialog() {
        DashboardSettings.updateChannel(host, "beta")
        host.dashboardChannelChanged()
        val checker = ViewModelProvider(host)[DashboardUpdateChecker::class.java]
        controller.recreate()
        host = controller.get()
        assertSame(checker, ViewModelProvider(host)[DashboardUpdateChecker::class.java])
        assertEquals(next, checker.state.value?.available)
        assertFalse(host.isFinishing)
        assertNotNull(host.window.decorView.row(R.string.dashboard_updates)
            .subtitle.compoundDrawablesRelative[2])
        assertNull(checker.takeFeedback())
        assertNull(ReflectionHelpers.getField<AlertDialog?>(host, "releaseDialog"))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowsHaveTouchTargetsAndFitCompactScreens() {
        AccessFixture.sponsor()
        render(unread = 7)
        checkDashboardColors()
        measureAndCheck("member")
        assertTrue(content.height < host.dp(440))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w390dp-h844dp-night-xhdpi")
    fun nightProfileUsesBrandPalette() {
        AccessFixture.sponsor()
        render(unread = 7)
        checkDashboardColors()
        measureAndCheck("member-night")
    }

    private fun checkDashboardColors() {
        val accent = host.getColor(R.color.attention)
        content.allViews.filterIsInstance<ProfileRow>().forEach { row ->
            val icon = row.getChildAt(0) as ImageView
            val background = (icon.background as GradientDrawable).color!!.defaultColor
            val ink = icon.imageTintList!!.defaultColor
            val header = background == host.getColor(R.color.theme)
            if (!header) assertEquals(host.getColor(R.color.accent_soft), background)
            assertEquals(host.getColor(if (header) R.color.on_theme else R.color.accent_ink), ink)
            assertTrue(ColorUtils.calculateContrast(ink, background) >= 3.0)
        }
        val badge = content.row(R.string.dashboard_messages).allViews.filterIsInstance<TextView>()
            .single { it.text.toString() == "7" }
        assertEquals(accent, (badge.background as GradientDrawable).color?.defaultColor)
        assertTrue(ColorUtils.calculateContrast(badge.currentTextColor, accent) >= 4.5)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi", fontScale = 1.5f)
    fun updateDotFitsLargeText() {
        render(signedIn = false)
        measureAndCheck("large")
        val subtitle = content.row(R.string.dashboard_updates).subtitle
        assertTrue(subtitle.width > subtitle.compoundPaddingEnd)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-w320dp-h640dp-night-xhdpi")
    fun narrowNightScreenKeepsAccountAndVersionReadable() {
        AccessFixture.sponsor()
        render(unread = 120)
        measureAndCheck("night")
        assertTrue(BuildConfig.VERSION_NAME in content.row(R.string.dashboard_updates).labels())
        AccessFixture.clear()
        render(signedIn = false)
        measureAndCheck("guest")
    }

    private fun measureAndCheck(name: String) {
        panels.showUpdate(next)
        val version = content.row(R.string.dashboard_updates).subtitle
        val dot = version.compoundDrawablesRelative[2] as GradientDrawable
        assertEquals(host.dp(8), dot.bounds.width())
        assertEquals(host.getColor(R.color.attention), dot.color?.defaultColor)
        val width = host.dp(host.resources.configuration.screenWidthDp)
        // The detached preview root has no window to inherit the resolved direction from.
        content.layoutDirection = host.resources.configuration.layoutDirection
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        content.layout(0, 0, width, content.measuredHeight)
        assertTrue(version.compoundPaddingEnd >= host.dp(16))
        content.allViews.filterIsInstance<ProfileRow>().forEach {
            assertTrue(it.height >= host.dp(48))
            assertTrue(it.isClickable && it.isFocusable)
        }
        content.allViews.filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }.forEach {
            assertTrue(it.width > 0)
            assertTrue(it.lineCount > 0)
        }
        val bitmap = Bitmap.createBitmap(width, content.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(com.google.android.material.color.MaterialColors.getColor(content,
            com.google.android.material.R.attr.colorSurface))
        content.draw(canvas)
        val bounds = Rect(0, 0, version.width, version.height)
        content.offsetDescendantRectToMyCoords(version, bounds)
        val centerX = bounds.right - version.paddingEnd - dot.bounds.width() / 2
        assertEquals(host.getColor(R.color.attention), bitmap.getPixel(centerX, bounds.centerY()))
        System.getenv("FKAD_PROFILE_PREVIEW")?.let { path ->
            File("$path-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
