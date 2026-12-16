package com.hujiayucc.hook.autoskip

import android.content.Context
import com.hujiayucc.hook.data.Data.prefsBridge
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

internal data class AutoSkipRuleData(
    val generation: Long = 0L,
    val sources: List<AutoSkipRuleSourceConfig> = emptyList(),
    val subscriptions: Map<String, List<AutoSkipRule>> = emptyMap(),
    val local: List<AutoSkipRule> = emptyList(),
    val disabled: Set<String> = emptySet(),
    val lastUpdateTime: Long = 0L
)

/** The service and rule editor both live in :autoskip. Only the commit holds the write lock. */
internal class RuleDataStore(
    private val load: () -> AutoSkipRuleData,
    private val persist: (AutoSkipRuleData) -> Unit
) {
    private data class Published(val revision: Long, val data: AutoSkipRuleData)

    private val revision = AtomicLong()
    @Volatile private var current: Published? = null

    fun read(): AutoSkipRuleData {
        current?.takeIf { it.revision == revision.get() }?.let { return it.data }
        synchronized(this) {
            while (true) {
                val start = revision.get()
                current?.takeIf { it.revision == start }?.let { return it.data }
                val loaded = load()
                if (start != revision.get()) continue
                current = Published(start, loaded)
                return loaded
            }
        }
    }

    @Synchronized
    fun update(expected: AutoSkipRuleData? = null, change: (AutoSkipRuleData) -> AutoSkipRuleData): Boolean {
        val before = read()
        // Compare identities so an intervening delete + re-add also invalidates the download.
        if (expected != null && before !== expected) return false
        val changed = change(before)
        if (changed === before) return true
        val next = changed.copy(generation = nextRuleGeneration(before.generation))
        persist(next)
        current = Published(revision.get(), next)
        return true
    }

    // Main-thread service callbacks must not wait for JSON serialization or fsync.
    fun invalidate() {
        revision.incrementAndGet()
    }
}

internal object AutoSkipRuleStorage {
    @Volatile private var store: RuleDataStore? = null

    fun get(context: Context): RuleDataStore = store ?: synchronized(this) {
        val app = context.applicationContext
        val directory = File(app.filesDir, "auto_skip")
        val file = File(directory, "rule_data_v1.json")
        store ?: RuleDataStore(
            load = {
                if (file.exists()) AutoSkipRuleFile.read(file)
                else LegacyAutoSkipRules.read(directory, app.prefsBridge)
            },
            persist = { AutoSkipRuleFile.write(file, it) }
        ).also { store = it }
    }

    fun onPreferencesChanged() {
        store?.invalidate()
    }
}

internal object AutoSkipRuleFile {
    fun write(file: File, data: AutoSkipRuleData) {
        val sources = JSONArray()
        for (source in data.sources) {
            sources.put(source.toJson().put("rules", data.subscriptions[source.id].orEmpty().toRuleArray()))
        }
        val json = JSONObject()
            .put("version", 1)
            .put("generation", data.generation)
            .put("lastUpdateTime", data.lastUpdateTime)
            .put("sources", sources)
            .put("local", data.local.toRuleArray())
            .put("disabled", JSONArray(data.disabled.sorted()))
        val directory = requireNotNull(file.parentFile)
        directory.mkdirs()
        val temp = File.createTempFile("rules-", ".tmp", directory)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(json.toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            // Files.move propagates a failed replacement, so no generation is published on failure.
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun read(file: File): AutoSkipRuleData {
        val json = JSONObject(file.readText())
        require(json.getInt("version") == 1) { "Unsupported rule file version" }
        val sourceArray = json.getJSONArray("sources")
        val subscriptions = linkedMapOf<String, List<AutoSkipRule>>()
        val sources = List(sourceArray.length()) { index ->
            val obj = sourceArray.getJSONObject(index)
            val source = requireNotNull(AutoSkipRuleSourceConfig.fromJson(obj))
            require(source.id !in subscriptions) { "Duplicate source id" }
            subscriptions[source.id] = obj.getJSONArray("rules").rules(AutoSkipRuleSource.SUBSCRIPTION, source.id)
            source
        }
        val disabled = json.getJSONArray("disabled")
        return AutoSkipRuleData(
            generation = json.getLong("generation"),
            sources = sources,
            subscriptions = subscriptions,
            local = json.getJSONArray("local").rules(AutoSkipRuleSource.LOCAL, "local"),
            disabled = List(disabled.length()) { disabled.getString(it) }.toSet(),
            lastUpdateTime = json.getLong("lastUpdateTime")
        )
    }

    private fun List<AutoSkipRule>.toRuleArray() = JSONArray().also { array ->
        forEach { array.put(it.toJson()) }
    }
}

internal fun JSONArray.rules(source: AutoSkipRuleSource, id: String): List<AutoSkipRule> =
    List(length()) { index ->
        requireNotNull(AutoSkipRule.fromJson(getJSONObject(index), source, id)).copy(source = source, sourceId = id)
    }
