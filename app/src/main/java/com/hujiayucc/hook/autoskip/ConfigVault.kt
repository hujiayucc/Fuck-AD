package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import android.content.Context
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.data.SdkHookerConfig
import com.hujiayucc.hook.ui.dashboard.SessionProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI


internal const val MAX_CONFIG_BYTES = 3 * 1024 * 1024 - 2048

/** Only public source locations can travel. Private feeds and their caches stay on this device. */
internal fun publicFeed(url: String): Boolean = runCatching {
    val uri = URI(url)
    uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.userInfo == null &&
        uri.query == null && uri.fragment == null && uri.port == -1 &&
        (url == OFFICIAL_URL || uri.rawPath.orEmpty() in setOf("", "/", "/rules.json", "/rules.json5") ||
            (uri.host == "raw.githubusercontent.com" &&
                Regex("/[A-Za-z0-9._/-]{3,400}\\.json5?").matches(uri.rawPath)))
}.getOrDefault(false)

private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)*")

private fun JSONArray.strings(): List<String> = List(length()) {
    (get(it) as String).also { value -> require(value.isNotBlank() && value.length <= 1024) }
}

private fun portableFeature(key: String, value: Any?): Boolean {
    val parts = key.split(':')
    if (parts.size !in 2..3 || !packagePattern.matches(parts[1])) return false
    if (parts.size == 3) return parts[0] == "source" && value is Boolean &&
        AutoSkipRuleSource.entries.any { it.name == parts[2] }
    return when (parts[0]) {
        "protected","active" -> value is Boolean
        "cooldown" -> (value is Long || value is Int) && (value as Number).toLong() in 0L..3600000L
        "except" -> value is JSONArray && value.strings().all { it.isNotBlank() }
        else -> false
    }
}

internal data class PortableFeed(val id: String, val url: String, val enabled: Boolean)

internal class PortableConfig(val json: JSONObject, val savedRules: AutoSkipRuleData? = null) {
    val local = json.getJSONArray("local").rules(AutoSkipRuleSource.LOCAL,"local")
    val disabled = json.getJSONArray("disabled").strings().toSet()
    val feeds = json.getJSONArray("feeds").let { array ->
        List(array.length()) { array.getJSONObject(it) }.map {
            val url = it.get("url") as String
            require(publicFeed(url))
            val id = it.get("id") as String
            require(id.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,119}")))
            PortableFeed(id,url,it.get("enabled") as Boolean)
        }
    }
    val sdk = json.getJSONObject("sdk")
    val features = json.getJSONObject("features")
    val mode = json.getString("mode")
    val packages = listOf("autoSkipEnabledPackages","autoSkipBlockedPackages",AutoSkipSettings.MANUALLY_EXCLUDED)
        .associateWith { key -> json.getJSONArray(key).strings().also { list -> require(list.all(packagePattern::matches)) } }

    init {
        require(json.getInt("schema") == 1 && AutoSkipAppMode.entries.any { it.preferenceValue == mode })
        require(local.size <= 10000 && local.map { it.id }.distinct().size == local.size)
        require(local.all { AutoSkipRuleParser.hasExecutableMatcher(it) })
        require(feeds.size <= 256 && feeds.distinctBy { it.url }.size == feeds.size && feeds.distinctBy { it.id }.size == feeds.size)
        features.keys().forEach { key -> require(portableFeature(key,features.get(key))) }
        sdk.keys().forEach { pkg ->
            require(packagePattern.matches(pkg))
            val settings = sdk.getJSONObject(pkg)
            settings.keys().forEach { id -> require(id in SdkHookerConfig.sdkNames && settings.get(id) is Boolean) }
        }
    }

    /** GKD IDs are prefixed by the source ID. Keep local IDs for already cached feeds. */
    fun mapSources(existing: List<AutoSkipRuleSourceConfig>): PortableConfig {
        val ids = feeds.associate { src ->
            src.id to (existing.firstOrNull { it.url == src.url }?.id ?: src.id)
        }
        if (ids.all { it.key == it.value }) return this
        val prefixes = ids.keys.sortedByDescending { it.length }
        fun mapped(value: String): String {
            val prefix = prefixes.firstOrNull { value.startsWith("$it.") } ?: return value
            return ids.getValue(prefix) + value.removePrefix(prefix)
        }
        val copy = JSONObject(json.toString())
        copy.put("disabled",JSONArray(disabled.map(::mapped)))
        val options = copy.getJSONObject("features")
        options.keys().asSequence().toList().filter { it.startsWith("except:") }.forEach { key ->
            options.put(key,JSONArray(options.getJSONArray(key).strings().map(::mapped)))
        }
        feeds.forEachIndexed { index,src ->
            copy.getJSONArray("feeds").getJSONObject(index).put("id",ids.getValue(src.id))
        }
        return PortableConfig(copy,savedRules)
    }

    fun describe(c: Context) = c.getString(
        R.string.skip_extra_backup_summary, local.size, disabled.size, feeds.size,
        packages.values.sumOf { it.size }, sdk.length()
    )
}

internal class ConfigVault(private val c: Context) {
    private val store = AutoSkipRuleStorage.get(c)
    private val previous = File(c.noBackupFilesDir,"config-before-restore.json")
    private val saved = File(c.noBackupFilesDir,"previous-rules.json")
    fun previous(): PortableConfig = synchronized(store) {
        val json = JSONObject(AutoSkipAtomicFile.readText(previous))
        val snapshot = AutoSkipRuleFile.read(saved)
        require(snapshot.generation == json.getLong("generation"))
        PortableConfig(json.getJSONObject("config"),snapshot)
    }
    fun hasPrevious() = AutoSkipAtomicFile.exists(previous)

    fun export(): String = synchronized(store) {
        val data = store.read()
        val prefs = c.prefsBridge
        val features = JSONObject()
        c.featurePrefs().all.toSortedMap().forEach { (key, raw) ->
            val value = if (raw is Set<*>) JSONArray(raw.filterIsInstance<String>().sorted()) else raw
            if (portableFeature(key,value)) features.put(key,value)
        }
        val config = JSONObject().put("schema",1)
            .put("mode",AutoSkipSettings.appMode(c).preferenceValue)
            .put("autoSkipEnabledPackages",JSONArray(AutoSkipSettings.appPackages(c,AutoSkipAppMode.WHITELIST).sorted()))
            .put("autoSkipBlockedPackages",JSONArray(AutoSkipSettings.appPackages(c,AutoSkipAppMode.BLACKLIST).sorted()))
            .put(AutoSkipSettings.MANUALLY_EXCLUDED,JSONArray(prefs.getString(AutoSkipSettings.MANUALLY_EXCLUDED,null) ?: "[]"))
            .put("sdk", SessionProvider.sdkConfig(c))
            .put("features",features)
            .put("disabled",JSONArray(data.disabled.sorted()))
            .put("local",JSONArray(data.local.map { it.toJson() }))
            .put("feeds",JSONArray(data.sources.filter { publicFeed(it.url) }.map {
                JSONObject().put("id",it.id).put("url",it.url).put("enabled",it.enabled)
            }))
        PortableConfig(config)
        config.toString().also { require(it.toByteArray().size <= MAX_CONFIG_BYTES) }
    }

    /** Compare the previewed baseline inside the rule lock. Never apply a stale preview. */
    fun restore(input: PortableConfig, expectedHash: String) = synchronized(store) {
        check(DeviceAccess.allowed)
        val original = export()
        check(sha256(original) == expectedHash)
        val before = store.read()
        val cache = input.savedRules ?: before
        val target = input.mapSources(cache.sources)
        val privateFeeds = before.sources.filterNot { publicFeed(it.url) }
        val feeds = target.feeds.map { feed ->
            cache.sources.firstOrNull { it.url == feed.url }?.copy(enabled = feed.enabled)
                ?: AutoSkipRuleSourceConfig(feed.id,feed.url,feed.enabled,0,"")
        } + privateFeeds
        require(feeds.distinctBy { it.id }.size == feeds.size)
        val subscriptions = feeds.associate { feed ->
            val source = if (publicFeed(feed.url)) cache else before
            val matches = source.sources.any { it.id == feed.id && it.url == feed.url }
            feed.id to if (matches) source.subscriptions[feed.id].orEmpty() else emptyList()
        }
        val next = before.copy(local = target.local, disabled = target.disabled, sources = feeds,
            subscriptions = subscriptions)
        AutoSkipRuleFile.write(saved,before)
        AutoSkipAtomicFile.writeText(previous,JSONObject().put("generation",before.generation)
            .put("config",JSONObject(original)).toString())
        val bridge = c.prefsBridge
        val local = c.featurePrefs()
        fun write(config: PortableConfig) {
            val app = bridge.edit().putString("autoSkipAppMode", config.mode)
            config.packages.forEach { (key,values) -> app.putString(key,JSONArray(values).toString()) }
            check(app.commit())
            val editor = local.edit()
            local.all.keys.filter { it.substringBefore(':') in setOf("protected","active","source","cooldown","except") }
                .forEach(editor::remove)
            config.features.keys().forEach { key ->
                when (val value = config.features.get(key)) {
                    is Boolean -> editor.putBoolean(key,value)
                    is Number -> editor.putLong(key,value.toLong())
                    is JSONArray -> editor.putStringSet(key,value.strings().toSet())
                }
            }
            check(editor.commit())
        }
        val prior = PortableConfig(JSONObject(original))
        var sdkChanged = false
        SkipPolicy.changed()
        try {
            check(DeviceAccess.allowed)
            write(target)
            SessionProvider.replaceSdkConfig(c, prior.sdk, target.sdk)
            sdkChanged = target.sdk.toString() != prior.sdk.toString()
            check(store.update(before) { next })
        } catch (failure: Exception) {
            if (sdkChanged) {
                runCatching { SessionProvider.replaceSdkConfig(c, target.sdk, prior.sdk) }
                    .exceptionOrNull()?.let(failure::addSuppressed)
            }
            runCatching { write(prior) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        } finally {
            SkipPolicy.changed()
        }
    }
}
