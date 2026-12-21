package com.hujiayucc.hook.autoskip

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.view.ViewGroup
import com.hujiayucc.hook.ui.dashboard.HitLogRow
import com.hujiayucc.hook.ui.dashboard.captureDashboard
import com.hujiayucc.hook.ui.dashboard.dp
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data
import org.json.JSONObject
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HitLogHostTest {
    private lateinit var context: Context
    private val app get() = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
    private val hit get() = AutoSkipHitLog(
        LocalDate.now().atTime(12, 34, 56).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        context.packageName, "Screen", "rule.1", "$app / Close", "gesture", 42, 99,
        "ok; verified: target disappeared", "source.one", "Example feed"
    )

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
        Data.invalidateRemote()
        context.featurePrefs().edit().putBoolean("legacyImported", true).commit()
    }

    @After fun cleanup() {
        ReflectionHelpers.getStaticField<ActivityLedger?>(AutoSkipHitLogStore::class.java, "database")?.close()
        ReflectionHelpers.setStaticField(AutoSkipHitLogStore::class.java, "database", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
    }

    @Test fun logLineKeepsTheOriginalSourceAndOmitsVerificationAndDebugFields() {
        val formatter = HitLogFormatter(context)
        val expected = "12:34:56 $app Example feed / Close"
        val original = hit
        val restored = requireNotNull(AutoSkipHitLog.fromJson(original.toJson()))
        assertEquals(original, restored)
        for (result in listOf(original.result, "ok; verified: target still visible", "ok", "error")) {
            assertEquals(expected, formatter.entry(restored.copy(result = result)).line)
        }
        val older = original.copy(time = LocalDate.of(2020, 2, 3).atTime(4, 5, 6)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        assertTrue(formatter.entry(older).line.startsWith("02-03 04:05:06 "))
        for ((id, label) in listOf("builtin" to R.string.auto_skip_filter_builtin, "local" to R.string.auto_skip_filter_local)) {
            assertEquals(context.getString(label) + " / Close", formatter.entry(hit.copy(sourceId = id, sourceName = "")).title)
        }
    }

    @Test fun oldRowsResolveKnownRulesWithoutExposingSubscriptionUrls() {
        val source = AutoSkipRuleSourceConfig("source.one", "https://example.org/rules?token=secret", true, 0, "", name = "Renamed")
        val rule = requireNotNull(AutoSkipRule.fromJson(JSONObject().put("id", hit.ruleId)
            .put("name", hit.ruleName).put("packageName", hit.packageName), AutoSkipRuleSource.SUBSCRIPTION, source.id))
        val other = source.copy(id = "source.two", name = "")
        val store = AutoSkipRuleStorage.get(context)
        assertTrue(store.update { it.copy(sources = listOf(source, other), subscriptions = mapOf(source.id to listOf(rule))) })
        val legacy = requireNotNull(AutoSkipHitLog.fromJson(hit.toJson().apply { remove("sourceId"); remove("sourceName") }))
        val formatter = HitLogFormatter(context)
        assertEquals("Example feed / Close", formatter.entry(hit).title)
        assertEquals("Renamed / Close", formatter.entry(legacy).title)
        assertEquals("example.org / Close", formatter.entry(legacy.copy(sourceId = other.id)).title)
        assertEquals(context.getString(R.string.dashboard_log_unknown_source) + " / Old", formatter.entry(legacy.copy(ruleName = "Old")).title)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
    fun logLayout() = checkLayout("light")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w390dp-h844dp-night-xhdpi")
    fun darkLogLayout() = checkLayout("dark")

    private fun checkLayout(style: String) {
        val names = listOf("星河视频", "轻阅", "城市地图", "云端音乐", "今日快讯")
        for (i in 0..6) {
            val pkg = "example.app" + (i % names.size)
            if (i < names.size) shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply {
                    packageName = pkg
                    nonLocalizedLabel = names[i]
                }
            })
            AutoSkipHitLogStore.recordHit(context, hit.copy(
                packageName = pkg, time = hit.time - i * 61000L,
                ruleName = listOf("开屏广告", "首页弹窗", "出行推荐")[i % 3],
                sourceName = if (i % 2 == 0) "官方订阅" else "本地规则"))
        }
        val writer = ReflectionHelpers.getStaticField<ThreadPoolExecutor>(AutoSkipHitLogStore::class.java, "writer")
        writer.submit {}.get(10, TimeUnit.SECONDS)
        val intent = Intent(context, ControlCenterActivity::class.java).putExtra("page", "logs")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val list = (1..200).firstNotNullOfOrNull {
                shadowOf(Looper.getMainLooper()).idle()
                root.allViews.filterIsInstance<ListView>().firstOrNull { it.count == 7 }
                    .also { if (it == null) Thread.sleep(20) }
            } ?: error("Log list did not load")
            root.captureDashboard("logs-$style", 800)
            assertEquals(screen.dp(1), list.dividerHeight)
            val row = list.getChildAt(0) as HitLogRow
            assertTrue(row.height >= screen.dp(64))
            assertEquals(screen.dp(12), row.paddingTop)
            assertEquals(screen.dp(12), row.paddingBottom)
            assertEquals(listOf("12:34:56", names.first(), "官方订阅 / 开屏广告"),
                row.allViews.filterIsInstance<TextView>().map { it.text.toString() }.toList())
            val clear = screen.findViewById<ViewGroup>(android.R.id.content).allViews
                .filterIsInstance<androidx.appcompat.widget.Toolbar>().first().menu.getItem(0)
            assertEquals(screen.getString(R.string.auto_skip_clear_logs), clear.title.toString())
        }
    }

    @Test fun logsAndHomeShareTheSameLineAndFiltersMatchAppsAndSourceNames() {
        AutoSkipHitLogStore.recordHit(context, hit.copy(
            time = hit.time - 1_000, packageName = "other.app", ruleName = "Other", result = "ok"
        ))
        AutoSkipHitLogStore.recordHit(context, hit)
        val writer = ReflectionHelpers.getStaticField<ThreadPoolExecutor>(AutoSkipHitLogStore::class.java, "writer")
        val summary = writer.submit<JSONObject> { AutoSkipHitLogStore.summary(context) }.get(10, TimeUnit.SECONDS)
        val line = summary.getJSONArray("recent").getJSONObject(0).getString("displayLine")
        assertEquals("12:34:56 $app Example feed / Close", line)
        assertEquals(1, summary.getInt("total"))
        val intent = Intent(context, ControlCenterActivity::class.java).putExtra("page", "logs")
        Robolectric.buildActivity(ControlCenterActivity::class.java, intent).use { controller ->
            val screen = controller.setup().get()
            val root = screen.window.decorView
            val list = (1..200).firstNotNullOfOrNull {
                shadowOf(Looper.getMainLooper()).idle()
                root.allViews.filterIsInstance<ListView>().firstOrNull { it.count == 2 }
                    .also { if (it == null) Thread.sleep(20) }
            } ?: error("Log list did not load")
            assertEquals(line, (list.getItemAtPosition(0) as HitLogEntry).line)
            root.allViews.filterIsInstance<TextView>().first { it.text == screen.getString(R.string.dashboard_apps) }.performClick()
            val apps = (ShadowDialog.getLatestDialog() as AlertDialog).listView
            val selected = (1 until apps.count).single { apps.getItemAtPosition(it).toString().endsWith(context.packageName) }
            assertTrue(apps.performItemClick(null, selected, apps.getItemIdAtPosition(selected)))
            assertEquals(1, list.count)
            assertEquals(line, (list.getItemAtPosition(0) as HitLogEntry).line)
            val search = root.allViews.filterIsInstance<EditText>().first()
            search.setText("other feed")
            assertEquals(0, list.count)
            search.setText("example feed")
            assertEquals(1, list.count)
            assertTrue(list.performItemClick(null, 0, 0))
            val dialog = ShadowDialog.getLatestDialog()
            val texts = requireNotNull(dialog.window).decorView.allViews.filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertTrue(texts.any { it.contains("Example feed / Close") })
            assertFalse(texts.any { it.contains("verified") || it.contains("Confirmed") || it.contains("已确认") })
            dialog.dismiss()
        }
    }
}
