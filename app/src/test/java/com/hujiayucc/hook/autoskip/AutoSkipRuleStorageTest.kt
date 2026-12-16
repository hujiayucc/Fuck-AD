package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.data.TestPreferences
import com.hujiayucc.hook.ui.activity.RuleFilter
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutoSkipRuleStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source = AutoSkipRuleSourceConfig("a", "https://example.org/a", true, 10L, "ok")
    private val rule = AutoSkipRule(
        "skip", "Skip", true, "example.test", "*", 10, 3000L, 250L,
        AutoSkipMatch(text = listOf("skip ad"), region = AutoSkipRegion("top_right")),
        AutoSkipAction(), AutoSkipRuleSource.SUBSCRIPTION, source.id
    )
    private val initial = AutoSkipRuleData(
        generation = 11L, sources = listOf(source), subscriptions = mapOf(source.id to listOf(rule)),
        local = listOf(rule.copy(id = "local", source = AutoSkipRuleSource.LOCAL, sourceId = "local")),
        disabled = setOf("old"), lastUpdateTime = 10L
    )

    @Test fun rebindRefreshesDataEvenWhenTwoStoresHaveTheSameGeneration() {
        var source = initial
        val store = RuleDataStore({ source }) {}
        val cache = GenerationCache<String>()
        fun read() = store.read().let { data ->
            cache.getOrBuild(data.generation, data) { data.sources.single().url }
        }
        assertEquals("https://example.org/a", read())
        source = initial.copy(sources = listOf(this.source.copy(url = "https://example.org/b")))
        store.invalidate()
        assertEquals("https://example.org/b", read())
    }

    @Test fun legacyMigrationPrefersEachSourceFileAndPreservesUserOverrides() {
        val prefs = TestPreferences()
        fun rules(name: String) = JSONArray().put(rule.copy(name = name).toJson())
        prefs.values["autoSkipRuleSources"] = JSONArray().put(source.toJson()).toString()
        prefs.values["autoSkipDisabledRuleIds"] = JSONArray().put("skip").toString()
        prefs.values["autoSkipLocalRules"] = rules("local").toString()
        prefs.values["autoSkipSubscriptionRules"] = JSONObject().put("a", rules("preferences")).toString()
        val old = prefs.values.toMap()
        val data = LegacyAutoSkipRules.load(prefs) { name ->
            if (name == "a.json") rules("file").toString() else null
        }
        assertEquals("file", data.subscriptions.getValue("a").single().name)
        assertEquals(AutoSkipRuleSource.LOCAL, data.local.single().source)
        assertEquals(setOf("skip"), data.disabled)
        assertEquals(old, prefs.values)
        val fallback = LegacyAutoSkipRules.load(prefs) { "corrupt source cache" }
        assertEquals("preferences", fallback.subscriptions.getValue("a").single().name)
        prefs.values.remove("autoSkipSubscriptionRules")
        val aggregate = LegacyAutoSkipRules.load(prefs) { name ->
            if (name == "subscription_rules.json") JSONObject().put("a", rules("aggregate")).toString() else null
        }
        assertEquals("aggregate", aggregate.subscriptions.getValue("a").single().name)
    }

    @Test fun failureDoesNotPublishNewRulesOrGeneration() {
        val store = RuleDataStore({ initial }) { throw IOException("disk full") }
        assertThrows(IOException::class.java) { store.update { it.copy(sources = emptyList()) } }
        assertSame(initial, store.read())
        assertEquals(11L, store.read().generation)
    }

    @Test fun staleDownloadCannotUndoDeleteDisableClearOrNewerUpdate() {
        val edits = listOf<(AutoSkipRuleData) -> AutoSkipRuleData>(
            { it.copy(sources = emptyList(), subscriptions = emptyMap()) },
            { it.copy(sources = listOf(source.copy(enabled = false))) },
            { it.copy(subscriptions = emptyMap()) },
            { it.copy(lastUpdateTime = 99) }
        )
        for (edit in edits) {
            var writes = 0
            val store = RuleDataStore({ initial }) { writes++ }
            val beforeDownload = store.read()
            assertTrue(store.update(change = edit))
            assertFalse(store.update(beforeDownload) { initial })
            assertEquals(1, writes)
            assertEquals(edit(initial).copy(generation = 12L), store.read())
        }
    }

    @Test fun ruleFileRoundTripsAndReplacesAllDataInOneCommit() {
        val file = temporary.newFile()
        AutoSkipRuleFile.write(file, initial)
        assertEquals(initial, AutoSkipRuleFile.read(file))
        val store = RuleDataStore({ AutoSkipRuleFile.read(file) }) { AutoSkipRuleFile.write(file, it) }
        store.update { it.copy(sources = emptyList(), subscriptions = emptyMap(), disabled = emptySet()) }
        assertEquals(12L, store.read().generation)
        assertEquals(store.read(), AutoSkipRuleFile.read(file))
        assertEquals(1, file.parentFile!!.listFiles()!!.size)
    }

    @Test fun corruptCurrentFileIsNeverSilentlyOverwritten() {
        val file = temporary.newFile()
        file.writeText("broken")
        val store = RuleDataStore({ AutoSkipRuleFile.read(file) }) { AutoSkipRuleFile.write(file, it) }
        assertThrows(org.json.JSONException::class.java) { store.update { initial } }
        assertEquals("broken", file.readText())
    }

    @Test fun json5CommentsUrlsAndSearchFiltersSurviveParsing() {
        val payload = """[
          // Import a local rule
          {id:'local.rule',name:'https://example.org/test',match:{text:['Skip Ad',],},},
        ]"""
        val parsed = AutoSkipRuleParser.parseRules(payload, AutoSkipRuleSource.LOCAL, "local")
        assertEquals("https://example.org/test", parsed.single().name)
        assertEquals(parsed, RuleFilter.LOCAL.applyTo(parsed, " skip ad "))
        assertTrue(RuleFilter.SUBSCRIPTION.applyTo(parsed, "skip").isEmpty())
    }
}
