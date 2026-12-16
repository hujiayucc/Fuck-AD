package com.hujiayucc.hook.autoskip

import android.content.SharedPreferences
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** The old caches are read only until the first successful save of the single rule file. */
internal object LegacyAutoSkipRules {
    private const val KEY_DISABLED_RULE_IDS = "autoSkipDisabledRuleIds"
    private const val KEY_SOURCES = "autoSkipRuleSources"
    private const val KEY_SUBSCRIPTION_RULES = "autoSkipSubscriptionRules"
    private const val KEY_LOCAL_RULES = "autoSkipLocalRules"
    private const val KEY_LAST_UPDATE_TIME = "autoSkipLastUpdateTime"
    private const val KEY_RULE_GENERATION = "autoSkipRuleGeneration"

    fun read(directory: File, prefs: SharedPreferences): AutoSkipRuleData =
        load(prefs) { name -> readJsonFile(directory, name) }

    internal fun load(prefs: SharedPreferences, readCache: (String) -> String?): AutoSkipRuleData {
        val sourcesJson = prefs.getString(KEY_SOURCES, null).orEmpty().ifBlank { "[]" }
        val sourceArray = JSONArray(sourcesJson)
        val sources = normalizeSources(List(sourceArray.length()) {
            requireNotNull(AutoSkipRuleSourceConfig.fromJson(sourceArray.getJSONObject(it)))
        })
        val oldRules = prefs.getString(KEY_SUBSCRIPTION_RULES, null)
            ?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.takeIf { it.length() > 0 }
        val legacyFile by lazy { readCache("subscription_rules.json")?.let(::JSONObject) }
        val subscriptions = sources.associate { source ->
            val array = readCache(source.cacheFile)
                ?.let { runCatching { JSONArray(it) }.getOrNull() }
                ?: (oldRules ?: legacyFile)?.optJSONArray(source.id)
                ?: JSONArray()
            source.id to array.rules(AutoSkipRuleSource.SUBSCRIPTION, source.id)
        }
        val disabled = JSONArray(prefs.getString(KEY_DISABLED_RULE_IDS, null).orEmpty().ifBlank { "[]" })
        val local = JSONArray(prefs.getString(KEY_LOCAL_RULES, null).orEmpty().ifBlank { "[]" })
        return AutoSkipRuleData(
            generation = prefs.getLong(KEY_RULE_GENERATION, 0L),
            sources = sources,
            subscriptions = subscriptions,
            local = local.rules(AutoSkipRuleSource.LOCAL, "local"),
            disabled = List(disabled.length()) { disabled.getString(it) }.toSet(),
            lastUpdateTime = prefs.getLong(KEY_LAST_UPDATE_TIME, 0L)
        )
    }

    private fun readJsonFile(directory: File, name: String): String? {
        val file = File(directory, name)
        return if (AutoSkipAtomicFile.exists(file)) AutoSkipAtomicFile.readText(file).ifBlank { null } else null
    }

    private fun normalizeSources(sources: List<AutoSkipRuleSourceConfig>): List<AutoSkipRuleSourceConfig> {
        return sources.map { source ->
            val cacheFile = normalizedCacheFile(source.cacheFile).ifBlank { cacheFileNameForSource(source) }
            if (source.cacheFile == cacheFile) source else source.copy(cacheFile = cacheFile)
        }
    }

    private fun normalizedCacheFile(value: String): String {
        val rawName = value.substringAfterLast('/').substringAfterLast('\\').trim()
        if (rawName.isBlank()) return ""
        val safeName = rawName.map { char ->
            when {
                char in 'a'..'z' -> char
                char in 'A'..'Z' -> char
                char in '0'..'9' -> char
                char == '.' || char == '_' || char == '-' -> char
                else -> '_'
            }
        }.joinToString("").trim('.', '_', '-').take(160)
        if (safeName.isBlank()) return ""
        return if (safeName.endsWith(".json", ignoreCase = true)) safeName else "$safeName.json"
    }

    private fun cacheFileNameForSource(source: AutoSkipRuleSourceConfig): String {
        return normalizedCacheFile(source.id).ifBlank { "source_${Integer.toHexString(source.url.hashCode())}.json" }
    }

}
