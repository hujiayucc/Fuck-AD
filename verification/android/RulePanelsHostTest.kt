package com.hujiayucc.hook.autoskip

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.core.view.allViews
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
import com.hujiayucc.hook.ui.dashboard.captureDashboard
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RulePanelsHostTest {
    private lateinit var app: Context
    private val now = 1797800400000L
    private val sources = listOf(
        AutoSkipRuleSourceConfig("official", OFFICIAL_URL, true, now, "新增 12 · 修改 5 · 移除 2"),
        AutoSkipRuleSourceConfig("news", "https://user:private@news.example/feed?token=hidden", true, now,
            "连接超时，请稍后再试", name = "每日精选"),
        AutoSkipRuleSourceConfig("reader", "https://books.example/rules", false, 0L, "")
    )

    @Before fun start() {
        app = RuntimeEnvironment.getApplication()
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
        Data.invalidateRemote()
        AccessFixture.sponsor()
        val rules = List(1000) { i ->
            val video = i == 0
            AutoSkipRule("example-$i", when (i) {
                0 -> "开屏广告跳过"
                1 -> "首页弹窗关闭"
                else -> "出行推荐 $i"
            }, i != 1, if (video) "example.video" else "example.reader", "*", 80 - i.coerceAtMost(80), 1000, 0,
                AutoSkipMatch(text = listOf(if (video) "跳过" else "关闭")), AutoSkipAction(),
                if (i == 1) AutoSkipRuleSource.LOCAL else AutoSkipRuleSource.SUBSCRIPTION,
                if (i == 1) "local" else "official")
        }
        AutoSkipRuleStorage.get(app).update { it.copy(sources = sources, local = listOf(rules[1]),
            subscriptions = mapOf("official" to rules.filter { it.sourceId == "official" }), lastUpdateTime = now) }
        RuleHistory(app, "official").save(rules.take(1))
        app.featurePrefs().edit().putBoolean("auto:official", true).putBoolean("auto:reader", true)
            .putLong("checked:official", now).putBoolean("ok:official", true).putLong("checked:news", now).commit()
    }

    @After fun stop() {
        AccessFixture.clear()
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
    }

    private fun await(condition: () -> Boolean) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(15)
        }
        error("UI state did not settle")
    }

    private fun View.texts() = allViews.filterIsInstance<TextView>().map { it.text.toString() }.toList()

    @Test fun light() = verify("light")
    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp-night-xhdpi")
    fun dark() = verify("dark")
    @Test @Config(qualifiers = "en-w320dp-h700dp-xhdpi", fontScale = 1.35f)
    fun narrow() = verify("compact")

    private fun verify(style: String) {
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "subscriptions")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            await { "每日精选" in root.texts() }
            root.captureDashboard("feeds-$style", if (style == "compact") 1900 else 1330)
            assertTrue("news.example" in root.texts())
            assertFalse(root.texts().any { "private" in it || "hidden" in it })
            val daily = root.allViews.filterIsInstance<MaterialSwitch>()
                .filter { it.text == screen.getString(R.string.skip_extra_subscription_daily) }.toList()
            assertEquals(2, daily.size)
            assertTrue(daily.first().isChecked)
            daily.first().performClick()
            assertFalse(app.featurePrefs().getBoolean("auto:official", true))
            assertTrue("0" in root.texts())
            assertTrue(screen.getString(R.string.feed_history) in root.texts())
        }
        Robolectric.buildActivity(AutoSkipRulesActivity::class.java).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<View>(R.id.main)
            val list = screen.findViewById<RecyclerView>(R.id.rule_list)
            val options = screen.findViewById<View>(R.id.advanced_options)
            val advanced = screen.findViewById<View>(R.id.advanced_button)
            await { list.adapter!!.itemCount >= 1000 }
            root.captureDashboard("auto-rules-$style", if (style == "compact") 960 else 948)
            assertTrue(list.childCount > 0)
            assertFalse(options.isVisible)
            assertTrue("开屏广告跳过" in list.texts())
            assertFalse(list.texts().any { "*[text~=" in it })
            advanced.performClick()
            assertTrue(options.isVisible)
            controller.pause().resume()
            assertTrue(options.isVisible)
            await { screen.findViewById<TextView>(R.id.keep_alive_status_text).text.isNotEmpty() }
            root.captureDashboard("advanced-$style", 1300)
            val daemonSwitch = screen.findViewById<MaterialSwitch>(R.id.daemon_keep_alive_switch)
            assertFalse(daemonSwitch.isChecked)
            daemonSwitch.performClick()
            val confirmation = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            confirmation.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            assertFalse(daemonSwitch.isChecked)
            assertFalse(AutoSkipKeepAliveCoordinator.busy)
            advanced.performClick()
            assertFalse(options.isVisible)
            list.scrollToPosition(950)
            root.captureDashboard("recycled-$style", 960)
            assertFalse("开屏广告跳过" in list.texts())
            val stats = AutoSkipRuleRepository(app).viewState().stats
            for ((filter, count) in listOf(R.id.filter_builtin to stats.builtin, R.id.filter_subscription to 999,
                R.id.filter_all to stats.total, R.id.filter_disabled to 1)) {
                screen.findViewById<View>(filter).performClick()
                await { list.adapter!!.itemCount == count }
            }
            screen.findViewById<View>(R.id.filter_local).performClick()
            await { list.adapter!!.itemCount == 1 }
            root.captureDashboard("filtered-$style", 960)
            assertEquals("首页弹窗关闭", list.findViewById<TextView>(R.id.rule_name).text.toString())
            assertFalse(list.findViewById<MaterialSwitch>(R.id.rule_switch).isChecked)
            list.getChildAt(0).performClick()
            val detail = ShadowDialog.getLatestDialog()
            assertTrue(detail.isShowing)
            detail.cancel()
            val toolbar = screen.findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar)
            val search = toolbar.menu.findItem(R.id.menu_search_rules)
            search.expandActionView()
            (search.actionView as SearchView).setQuery("no-such-rule", false)
            await { screen.findViewById<View>(R.id.empty_rules).isVisible }
            assertEquals(0, list.adapter!!.itemCount)
            (search.actionView as SearchView).setQuery("", false)
            await { list.adapter!!.itemCount == 1 }
            assertFalse(screen.findViewById<View>(R.id.empty_rules).isVisible)
        }
    }

    @Test fun sourceHistoryAndLongResultCanBeInspectedWithoutApplyingChanges() {
        val source = sources[0].copy(lastResult = "重试失败，".repeat(100))
        val store = AutoSkipRuleStorage.get(app)
        store.update { it.copy(sources = listOf(source)) }
        val before = store.read()
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "subscriptions")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            await { source.lastResult in root.texts() }
            root.captureDashboard("long-result", 840)
            fun label(id: Int) = root.allViews.filterIsInstance<TextView>().first { it.text == screen.getString(id) }
            val more = label(R.string.feed_more)
            assertTrue(more.isVisible)
            more.performClick()
            assertEquals(more, label(R.string.feed_less))
            more.performClick()
            (label(R.string.feed_history).parent.parent as View).performClick()
            val history = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            history.listView.performItemClick(null, 0, 0)
            val confirm = ShadowDialog.getLatestDialog()
            assertTrue(confirm.isShowing)
            assertNotSame(history, confirm)
            confirm.cancel()
            assertSame(before, store.read())
        }
    }

    @Test fun emptySubscriptionsStillOfferToolsAndOfficialSetup() {
        AutoSkipRuleStorage.get(app).update { AutoSkipRuleData() }
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "subscriptions")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<View>(android.R.id.content)
            await { screen.getString(R.string.auto_skip_no_subscriptions) in root.texts() }
            assertTrue(screen.getString(R.string.feed_tools) in root.texts())
            val id = if (com.hujiayucc.hook.BuildConfig.RULE_PUBLIC_KEY.isBlank())
                R.string.skip_extra_subscription_key_missing else R.string.skip_extra_subscription_add_official
            assertTrue(screen.getString(id) in root.texts())
        }
    }

    @Test fun readOnlyCanStopAutomaticUpdatesButCannotEnableThem() {
        AccessFixture.clear()
        val intent = Intent(app, ControlCenterActivity::class.java).putExtra("page", "subscriptions")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<View>(android.R.id.content)
            await { "每日精选" in root.texts() }
            val daily = root.allViews.filterIsInstance<MaterialSwitch>()
                .first { it.text == screen.getString(R.string.skip_extra_subscription_daily) }
            daily.performClick()
            assertFalse(daily.isChecked)
            daily.performClick()
            assertFalse(daily.isChecked)
            assertFalse(app.featurePrefs().getBoolean("auto:official", true))
            assertTrue(ShadowDialog.getLatestDialog().isShowing)
        }
    }
}
