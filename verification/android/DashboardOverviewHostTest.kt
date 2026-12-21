package com.hujiayucc.hook.ui.dashboard

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.view.allViews
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.R.attr
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import com.hujiayucc.hook.autoskip.AccessFixture
import com.hujiayucc.hook.data.Item
import com.hujiayucc.hook.ui.activity.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.Shadows.shadowOf
import java.io.File

internal fun View.captureDashboard(name: String, heightDp: Int? = null) {
    val w = context.dp(resources.configuration.screenWidthDp)
    layoutDirection = resources.configuration.layoutDirection
    measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
        if (heightDp == null) View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        else View.MeasureSpec.makeMeasureSpec(context.dp(heightDp), View.MeasureSpec.EXACTLY))
    layout(0, 0, w, measuredHeight)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(color(attr.colorSurface))
    draw(canvas)
    System.getenv("FKAD_PROFILE_PREVIEW")?.let { path ->
        File("$path-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DashboardOverviewHostTest {
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var host: MainActivity
    private lateinit var panels: DashboardPanels
    private val names = listOf("星河视频", "轻阅", "城市地图", "云端音乐", "今日快讯", "其他应用")
    private val packages = listOf("video", "reader", "map", "music", "news", "other").map { "example.$it" }

    @Before fun start() {
        controller = Robolectric.buildActivity(MainActivity::class.java)
        host = controller.get()
        shadowOf(host).setIsTaskRoot(true)
        val time = System.currentTimeMillis()
        DashboardSettings.preferences(host).edit().putBoolean("onboarding_seen", true)
            .putInt("release_stable_local_version_code", BuildConfig.VERSION_CODE)
            .putLong("release_stable_last_success_at", time)
            .putLong("release_stable_last_attempt_at", time).commit()
        ViewModelProvider(host, ViewModelProvider.AndroidViewModelFactory(host.application))[DashboardUpdateChecker::class.java]
        controller.setup()
        AccessFixture.sponsor()
        panels = DashboardPanels(host, DashboardOnline(host, DashboardApi(host)))
    }

    @After fun stop() {
        controller.close()
        AccessFixture.clear()
    }

    private fun exampleIcon(i: Int): Bitmap {
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.parseColor(listOf("#CD496B", "#50817F", "#487AC7", "#80478C", "#C4753D")[i % 5])
        canvas.drawRoundRect(0f, 0f, 96f, 96f, 26f, 26f, paint)
        val symbol = host.getDrawable(listOf(R.drawable.dashboard_ic_play, R.drawable.dashboard_ic_rules,
            R.drawable.dashboard_ic_search, R.drawable.dashboard_ic_feed, R.drawable.dashboard_ic_messages)[i % 5])!!
        symbol.setBounds(16, 16, 80, 80)
        symbol.draw(canvas)
        return bmp
    }

    private fun snapshot(): JSONObject {
        val rank = JSONArray()
        val hits = JSONArray()
        for ((i, name) in names.withIndex()) {
            rank.put(JSONObject().put("packageName", packages[i]).put("count", 128 - i * 19))
            hits.put(JSONObject().put("displayApp", name).put("displayTime", "12:3" + (6 - i) + ":28")
                .put("displayTitle", if (i == 1) "本地规则 / 首页弹窗" else "官方订阅 / 开屏广告"))
        }
        return JSONObject().put("enabled", true).put("rules", 1286).put("sources", 3)
            .put("today", 128).put("total", 12568).put("moduleAvailable", true)
            .put("moduleToday", 56).put("moduleTotal", 8326).put("statsEnabled", true)
            .put("week", JSONArray(listOf(36, 77, 46, 103, 91, 139, 128)))
            .put("moduleWeek", JSONArray(listOf(22, 54, 35, 44, 69, 82, 56)))
            .put("ranking", rank).put("moduleRanking", JSONArray().put(rank.getJSONObject(2)))
            .put("recent", hits)
    }

    private fun View.labels() = allViews.filterIsInstance<TextView>().map { it.text.toString() }.toList()

    @Test fun releasingAboveNavigationSwitchesTheVisiblePageAndTitle() {
        val root = host.findViewById<ViewGroup>(android.R.id.content)
        val nav = host.findViewById<DashboardNavigationView>(R.id.dashboard_navigation)
        val home = host.findViewById<View>(R.id.dashboard_home)
        val rules = host.findViewById<View>(R.id.dashboard_rules)
        val downTime = SystemClock.uptimeMillis()
        fun touch(action: Int, id: Int, outside: Boolean) {
            val tab = nav.findViewById<View>(id)
            val bounds = android.graphics.Rect()
            tab.getDrawingRect(bounds)
            root.offsetDescendantRectToMyCoords(tab, bounds)
            val y = if (outside) root.height / 2f else bounds.exactCenterY()
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), y, 0)
            try {
                assertTrue(root.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home, false)
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_apps, true)
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_rules, true)
        assertTrue(nav.findViewById<View>(R.id.dashboard_tab_rules).isActivated)
        assertEquals(R.id.dashboard_tab_home, nav.selectedItemId)
        assertTrue(home.isShown)
        assertFalse(rules.isShown)
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_rules, true)
        assertEquals(R.id.dashboard_tab_rules, nav.selectedItemId)
        assertTrue(rules.isShown)
        assertFalse(home.isShown)
        assertEquals(host.getString(R.string.dashboard_rules), host.supportActionBar?.title.toString())
    }

    @Test fun previewsAndEntryPoints() = verify("light")

    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp-night-xhdpi")
    fun nightPreviews() = verify("dark")

    @Test @Config(qualifiers = "en-w320dp-h700dp-xhdpi", fontScale = 1.35f)
    fun compactWithLargeType() = verify("compact")

    private fun verifyPalette(home: LinearLayout) {
        val pink = host.getColor(R.color.theme)
        assertEquals(0xffffa5c4.toInt(), pink)
        val header = host.findViewById<View>(R.id.main_active_status)
        assertEquals(pink, (header.background as android.graphics.drawable.GradientDrawable).color!!.defaultColor)
        for (id in listOf(R.id.main_status, R.id.main_framework, R.id.main_version, R.id.main_date)) {
            val label = host.findViewById<TextView>(id)
            val ink = ColorUtils.blendARGB(pink, label.currentTextColor, label.alpha)
            assertTrue(ColorUtils.calculateContrast(ink, pink) >= 4.5)
        }
        val buttons = home.allViews.filterIsInstance<MaterialButton>().toList()
        assertTrue(buttons.any { it.backgroundTintList?.defaultColor == pink })
        assertTrue(buttons.any { it.backgroundTintList?.defaultColor == host.getColor(R.color.accent_soft) })
        for (button in buttons) {
            val fill = button.backgroundTintList?.defaultColor ?: continue
            if (Color.alpha(fill) != 255) continue
            assertTrue(ColorUtils.calculateContrast(button.currentTextColor, fill) >= 4.5)
            button.iconTint?.let { assertTrue(ColorUtils.calculateContrast(it.defaultColor, fill) >= 3.0) }
        }
        val checked = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked)
        val search = host.findViewById<TextView>(R.id.dashboard_app_search)
        val soft = host.getColor(R.color.accent_soft)
        assertTrue(ColorUtils.calculateContrast(search.currentHintTextColor, soft) >= 4.5)
        assertTrue(ColorUtils.calculateContrast(host.getColor(R.color.accent_ink), soft) >= 4.5)
        val toggle = MaterialSwitch(host)
        assertEquals(pink, toggle.trackTintList!!.getColorForState(checked, 0))
        val thumb = toggle.thumbTintList!!.getColorForState(checked, 0)
        assertTrue(ColorUtils.calculateContrast(thumb, pink) >= 3.0)
        assertTrue(ColorUtils.calculateContrast(host.getColor(R.color.accent_ink), home.color(attr.colorSurfaceContainer)) >= 4.5)
    }

    private fun verifyNavigationGlass() {
        val nav = host.findViewById<DashboardNavigationView>(R.id.dashboard_navigation)
        val bitmap = Bitmap.createBitmap(nav.width, nav.height, Bitmap.Config.ARGB_8888)
        nav.draw(Canvas(bitmap))
        // Sample the empty part of each tab at the same height, away from icons and labels.
        fun sample(id: Int): Int {
            val tab = nav.findViewById<View>(id)
            val rect = android.graphics.Rect()
            tab.getDrawingRect(rect)
            nav.offsetDescendantRectToMyCoords(tab, rect)
            return bitmap.getPixel(rect.left + host.dp(12), rect.centerY())
        }
        val selected = sample(R.id.dashboard_tab_home)
        val track = sample(R.id.dashboard_tab_rules)
        val pink = host.getColor(R.color.theme)
        // The final image is opaque. Verify that the underlying track still contributes most of the color.
        val tint = (Color.green(selected) - Color.green(track)).toFloat() / (Color.green(pink) - Color.green(track))
        assertTrue("Expected a translucent pink selection, got $tint", tint in 0.08f..0.35f)
        for (attr in listOf(android.R.attr.state_checked, android.R.attr.state_activated)) {
            val state = intArrayOf(android.R.attr.state_enabled, attr)
            for (background in listOf(selected, track)) {
                assertTrue(ColorUtils.calculateContrast(nav.itemTextColor!!.getColorForState(state, 0), background) >= 4.5)
                assertTrue(ColorUtils.calculateContrast(nav.itemIconTintList!!.getColorForState(state, 0), background) >= 3.0)
            }
        }
    }

    private fun verify(mode: String) {
        val data = snapshot()
        panels.rankingApps = packages.mapIndexed { i, id -> id to RankingApp(names[i], exampleIcon(i)) }.toMap()
        val home = host.dashboardColumn()
        panels.renderHome(home, data)
        home.captureDashboard("home-$mode")
        verifyPalette(home)
        val body = host.findViewById<LinearLayout>(R.id.dashboard_home_content)
        panels.renderHome(body, data)
        host.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            .captureDashboard("dashboard-$mode", host.resources.configuration.screenHeightDp)
        verifyNavigationGlass()
        assertTrue(names[4] in home.labels())
        assertFalse(names[5] in home.labels())
        assertTrue(home.labels().none { it.startsWith("example.") })
        assertEquals(2, home.allViews.filterIsInstance<DashboardWeekChart>().count())
        assertEquals(3, home.allViews.filterIsInstance<HitLogRow>().count())
        val rules = host.dashboardColumn()
        panels.renderRules(rules, data)
        rules.captureDashboard("rules-$mode")
        assertEquals(3, rules.allViews.filterIsInstance<ProfileRow>().count { it.isClickable })
        assertEquals(3, rules.allViews.filterIsInstance<HitLogRow>().count())
        assertTrue("128" in rules.labels())
        val apps = host.findViewById<ViewGroup>(R.id.dashboard_apps)
        apps.visibility = View.VISIBLE
        apps.setPadding(0, 0, 0, 0)
        val list = apps.findViewById<ListView>(R.id.app_list)
        val adapter = list.adapter as DashboardApps
        adapter.update(packages.take(5).mapIndexed { i, id ->
            val icon = BitmapDrawable(host.resources, exampleIcon(i))
            val item = if (i == 2) null else Item(names[i], id,
                if (i == 1) arrayOf("1.0") else emptyArray(), "", icon)
            DashboardApp(id, names[i], if (i == 3) null else "2.0", if (i == 3) null else 2L, item, icon)
        })
        apps.captureDashboard("apps-$mode", 760)
        val filter = apps.findViewById<TextView>(R.id.dashboard_filter_button)
        assertTrue(filter.performClick())
        val choices = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        assertEquals(5, choices.count)
        choices.performItemClick(null, 1, choices.getItemIdAtPosition(1))
        assertEquals(host.getString(R.string.dashboard_installed), filter.text.toString())
        assertEquals(4, adapter.count)
        apps.findViewById<TextView>(R.id.dashboard_app_search).text = "example.map"
        assertEquals(1, adapter.count)
        apps.findViewById<TextView>(R.id.dashboard_app_search).text = ""
        assertEquals(4, adapter.count)
        panels.renderRules(rules, data.put("statsEnabled", false).put("recent", JSONArray()))
        assertTrue("—" in rules.labels())
        assertFalse(rules.allViews.any { it is HitLogRow })
        panels.renderHome(home, data)
        assertFalse(home.allViews.any { it is DashboardWeekChart })
        assertFalse(names[0] in home.labels())
    }

    @Test fun ranksResolveVisiblePackagesAndKeepMissingApps() {
        val data = snapshot()
        val rank = data.getJSONArray("ranking")
        rank.getJSONObject(0).put("packageName", host.packageName)
        val loader = RankingApps()
        val apps = loader.load(host, data)
        assertEquals(5, apps.size)
        assertEquals(host.applicationInfo.loadLabel(host.packageManager).toString(), apps.getValue(host.packageName).label)
        assertNotNull(apps.getValue(host.packageName).icon)
        assertEquals(RankingApp(packages[1], null), apps[packages[1]])
        assertSame(apps, loader.load(host, data))
        assertTrue(loader.load(host, data.put("statsEnabled", false)).isEmpty())
    }
}
