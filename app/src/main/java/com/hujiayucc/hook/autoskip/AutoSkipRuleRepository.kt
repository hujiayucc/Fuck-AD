package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.DeviceAccess

import androidx.core.content.edit
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import com.hujiayucc.hook.R
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class AutoSkipRuleRepository(private val context: Context) {
    private val appContext = context.applicationContext
    private val store = AutoSkipRuleStorage.get(appContext)

    fun rules(): List<AutoSkipRule> {
        return snapshot().rules
    }

    internal fun isProtected(pkg: String, activity: String?) =
        isSensitivePackage(pkg) || isSensitiveActivity(activity) || appContext.featurePrefs().getBoolean("protected:$pkg", false)

    fun executableRules(packageName: String, activity: String?, generation: Long? = null): List<AutoSkipRule> {
        if (!DeviceAccess.allowed) return emptyList()
        if (isProtected(packageName, activity) || !SkipPolicy.allowApp(appContext, packageName)) return emptyList()
        val snapshot = snapshot()
        if (generation != null && snapshot.generation != generation) return emptyList()
        val skipOnly = isKaraokeSplash(packageName, activity)
        return snapshot.rulesForPackage(packageName)
            .filter { rule ->
                (!skipOnly || rule.isBuiltinSkip) && rule.appliesTo(packageName, activity) &&
                    SkipPolicy.allowRule(appContext, packageName, rule)
            }
    }

    internal fun viewState(): AutoSkipRuleViewState {
        val data = store.read()
        val rules = snapshot(data).rules
        val stats = AutoSkipRuleStats(
            total = rules.size,
            enabled = rules.count { it.enabled },
            builtin = rules.count { it.source == AutoSkipRuleSource.BUILTIN },
            subscription = rules.count { it.source == AutoSkipRuleSource.SUBSCRIPTION },
            local = rules.count { it.source == AutoSkipRuleSource.LOCAL },
            sourceCount = data.sources.size,
            lastUpdateTime = data.lastUpdateTime
        )
        return AutoSkipRuleViewState(rules, stats, data.sources)
    }

    fun sources(): List<AutoSkipRuleSourceConfig> = store.read().sources

    private fun requireEditing() {
        check(DeviceAccess.allowed) { appContext.getString(AuthorR.string.access_read_only) }
    }

    fun addSource(url: String): AutoSkipUpdateResult = synchronized(store) {
        requireEditing()
        val normalized = url.trim()
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            return AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_invalid_url), 0, 0, 0)
        }
        if (sources().any { it.url == normalized }) {
            return AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_source_exists), 0, 0, 0)
        }
        val source = AutoSkipRuleSourceConfig(
            id = "source." + UUID.randomUUID(),
            url = normalized,
            enabled = true,
            lastUpdateTime = 0L,
            lastResult = appContext.getString(R.string.auto_skip_result_added)
        )
        store.update { it.copy(sources = it.sources + source) }
        AutoSkipUpdateResult(true, appContext.getString(R.string.auto_skip_result_source_added), 0, 0, 0)
    }

    internal fun prepareNew(url: String): PreparedUpdate {
        requireEditing()
        val normalized = url.trim()
        require(normalized.startsWith("https://") || normalized.startsWith("http://")) {
            appContext.getString(R.string.auto_skip_result_invalid_url)
        }
        val start = store.read()
        val existing = start.sources.firstOrNull { it.url == normalized }
        val staged = existing?.copy(enabled = true) ?: AutoSkipRuleSourceConfig(
            "source." + UUID.randomUUID(), normalized, true, 0L, "")
        val sources = if (existing == null) start.sources + staged else start.sources.map {
            if (it == existing) staged else it
        }
        return prepare(start, sources, staged.id, true)
    }

    fun setSourceEnabled(sourceId: String, enabled: Boolean): AutoSkipUpdateResult = synchronized(store) {
        requireEditing()
        val target = sources().firstOrNull { it.id == sourceId } ?: return sourceNotFound()
        if (target.enabled != enabled) {
            store.update { data ->
                data.copy(sources = data.sources.map { if (it.id == sourceId) it.copy(enabled = enabled) else it })
            }
        }
        AutoSkipUpdateResult(
            true,
            appContext.getString(if (enabled) R.string.auto_skip_result_source_enabled else R.string.auto_skip_result_source_disabled),
            0,
            0,
            0
        )
    }

    private fun sourceNotFound() =
        AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_source_not_found), 0, 0, 1)

    fun deleteSource(sourceId: String): AutoSkipUpdateResult = synchronized(store) {
        requireEditing()
        val target = sources().firstOrNull { it.id == sourceId } ?: return sourceNotFound()
        val removed = store.read().subscriptions[sourceId].orEmpty().size
        store.update { data ->
            data.copy(
                sources = data.sources.filterNot { it.id == sourceId },
                subscriptions = data.subscriptions - sourceId,
                lastUpdateTime = System.currentTimeMillis()
            )
        }
        RuleHistory(appContext,sourceId).clear()
        appContext.featurePrefs().edit {
            remove("auto:$sourceId")
            remove("wifi:$sourceId")
            remove("checked:$sourceId")
            remove("ok:$sourceId")
        }
        AutoSkipUpdateResult(
            success = true,
            message = appContext.getString(R.string.auto_skip_result_source_deleted),
            added = 0,
            changed = 0,
            failed = 0,
            removed = removed,
            details = target.url
        )
    }

    internal class PreparedUpdate(
        val result: AutoSkipUpdateResult,
        val overlaps: List<String>,
        val applyUpdate: () -> AutoSkipUpdateResult
    )

    internal fun prepare(only: String? = null): PreparedUpdate {
        requireEditing()
        val start = store.read()
        return prepare(start,start.sources,only,false)
    }

    private fun prepare(start: AutoSkipRuleData, sources: List<AutoSkipRuleSourceConfig>,
                        only: String?, fullEnable: Boolean): PreparedUpdate {
        requireEditing()
        val state = SourceUpdateState(start.subscriptions)
        val targets = sources.filter { it.enabled && (only == null || only == it.id) }
        require(targets.isNotEmpty()) { appContext.getString(R.string.auto_skip_result_no_enabled_source) }
        val enable = if (fullEnable) targets.map { it.url }.toSet() else emptySet()
        sources.forEach { source ->
            requireEditing()
            if (source in targets) updateSource(source, enable, state)
            else state.updatedSources.add(source)
        }
        val result = sourceUpdateResult(state)
        val overlaps = detectConflicts(start.copy(sources = sources, subscriptions = state.newRules), 25)
        return PreparedUpdate(result,overlaps) {
            requireEditing()
            if (state.shouldPersistRules && !persistSourceUpdate(start, state)) {
                AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_changed_during_update), 0, 0, 1)
            } else result
        }
    }

    internal fun detectConflicts(data: AutoSkipRuleData = store.read(), limit: Int = Int.MAX_VALUE): List<String> =
        conflicts(builtinRules() + data.sources.filter { it.enabled }.flatMap { data.subscriptions[it.id].orEmpty() } + data.local, limit)

    internal fun rollback(id: String, version: Long) = synchronized(store) {
        requireEditing()
        val data = store.read()
        require(data.sources.any { it.id == id })
        val history = RuleHistory(appContext,id)
        val restored = history.read(version)
        require(restored.isNotEmpty())
        history.save(data.subscriptions[id].orEmpty())
        check(appContext.featurePrefs().edit().putBoolean("auto:$id",false).commit())
        check(store.update(data) {
            val now = System.currentTimeMillis()
            it.copy(subscriptions = it.subscriptions + (id to restored), lastUpdateTime = now,
                sources = it.sources.map { src -> if (src.id != id) src else src.copy(
                    lastUpdateTime = now, lastResult = appContext.getString(R.string.skip_extra_subscription_rolled_back)) })
        })
        SkipPolicy.changed()
    }

    private fun updateSource(
        source: AutoSkipRuleSourceConfig,
        urlsForFullEnable: Set<String>,
        state: SourceUpdateState
    ) {
        if (!source.enabled) {
            state.updatedSources.add(source)
            return
        }
        runCatching { downloadRules(source) }
            .onSuccess { downloaded -> applyDownloadedRules(source, downloaded, urlsForFullEnable, state) }
            .onFailure { error ->
                val message = error.message ?: appContext.getString(R.string.auto_skip_update_failed)
                recordSourceFailure(
                    source,
                    message,
                    appContext.getString(R.string.auto_skip_result_detail_failed, compactUrl(source.url), message),
                    state
                )
            }
    }

    private fun applyDownloadedRules(
        source: AutoSkipRuleSourceConfig,
        downloaded: AutoSkipRuleParser.ParsedRules,
        urlsForFullEnable: Set<String>,
        state: SourceUpdateState
    ) {
        val rules = downloaded.rules
        val previous = state.oldRules[source.id].orEmpty()
        when (downloadedRuleRejection(previous.size, rules.size)) {
            DownloadedRuleRejection.EMPTY -> {
                recordSourceFailure(
                    source,
                    appContext.getString(R.string.auto_skip_result_empty_rules),
                    appContext.getString(R.string.auto_skip_result_detail_empty_rules, compactUrl(source.url)),
                    state
                )
                return
            }
            DownloadedRuleRejection.ABNORMAL_DECREASE -> {
                recordSourceFailure(
                    source,
                    appContext.getString(R.string.auto_skip_result_abnormal_rule_decrease),
                    appContext.getString(
                        R.string.auto_skip_result_detail_abnormal_decrease,
                        compactUrl(source.url),
                        previous.size,
                        rules.size
                    ),
                    state
                )
                return
            }
            null -> Unit
        }

        val diff = diffRules(previous, rules)
        state.recordDiff(diff)
        state.packagesToEnable.addAll(
            if (source.url in urlsForFullEnable) {
                packageNamesForAutoEnable(rules)
            } else {
                packagesForAutoEnable(previous, rules)
            }
        )
        state.recordSuccess()
        state.newRules[source.id] = rules
        state.updatedSources.add(
            source.copy(
                lastUpdateTime = System.currentTimeMillis(),
                name = downloaded.subscriptionName,
                lastResult = appContext.getString(
                    R.string.auto_skip_result_source_update_detail,
                    diff.added,
                    diff.changed,
                    diff.removed,
                    rules.size
                )
            )
        )
        state.detailLines.add(
            appContext.getString(
                R.string.auto_skip_result_detail_source_update,
                compactUrl(source.url),
                diff.added,
                diff.changed,
                diff.removed,
                rules.size
            )
        )
    }

    private fun recordSourceFailure(
        source: AutoSkipRuleSourceConfig,
        result: String,
        detail: String,
        state: SourceUpdateState
    ) {
        state.recordFailure()
        state.updatedSources.add(
            source.copy(lastUpdateTime = System.currentTimeMillis(), lastResult = result)
        )
        state.detailLines.add(detail)
    }

    private fun persistSourceUpdate(start: AutoSkipRuleData, state: SourceUpdateState): Boolean = synchronized(store) {
        requireEditing()
        val committed = store.update(expected = start) { data ->
            for ((id, rules) in state.newRules) {
                val old = data.subscriptions[id].orEmpty()
                if (old != rules) RuleHistory(appContext,id).save(old)
            }
            data.copy(
                sources = state.updatedSources.toList(),
                subscriptions = state.newRules.toMap(),
                lastUpdateTime = System.currentTimeMillis()
            )
        }
        if (committed) {
            AutoSkipSettings.addEnabledPackages(appContext, state.packagesToEnable)
            SkipPolicy.changed()
        }
        committed
    }

    private fun sourceUpdateResult(state: SourceUpdateState): AutoSkipUpdateResult {
        return AutoSkipUpdateResult(
            success = state.successful > 0,
            message = if (state.failed == 0) {
                appContext.getString(R.string.auto_skip_result_update_complete)
            } else {
                appContext.getString(R.string.auto_skip_result_update_complete_failed, state.failed)
            },
            added = state.added,
            changed = state.changed,
            failed = state.failed,
            removed = state.removed,
            details = state.detailLines.joinToString("\n")
        )
    }

    internal fun prepareLocalImport(uri: Uri, cancellation: CancellationSignal = CancellationSignal()): PreparedUpdate {
        requireEditing()
        val readError = appContext.getString(R.string.auto_skip_rule_read_failed)
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { readError }
        cancellation.throwIfCanceled()
        val text = try {
            val asset = appContext.contentResolver.openAssetFileDescriptor(uri, "r", cancellation)
            requireNotNull(asset) { readError }.use { descriptor ->
                descriptor.createInputStream().use { stream ->
                    cancellation.setOnCancelListener {
                        try {
                            stream.close()
                        } catch (_: IOException) {
                            // The read loop also checks the cancellation signal.
                        }
                    }
                    try {
                        readRuleText(stream, cancellation)
                    } finally {
                        cancellation.setOnCancelListener(null)
                    }
                }
            }
        } catch (failure: IOException) {
            throw IllegalArgumentException(readError, failure)
        } catch (failure: SecurityException) {
            throw IllegalArgumentException(readError, failure)
        }
        return prepareLocalImport(text, cancellation)
    }

    private fun readRuleText(stream: InputStream, cancellation: CancellationSignal? = null): String =
        stream.limitedText(MAX_RULE_BYTES, appContext.getString(R.string.auto_skip_rule_too_large), cancellation)

    private fun checkRuleSize(json: String) {
        require(json.length <= MAX_RULE_BYTES &&
            (json.length <= MAX_RULE_BYTES / 3 || json.toByteArray().size <= MAX_RULE_BYTES)) {
            appContext.getString(R.string.auto_skip_rule_too_large)
        }
    }

    internal fun prepareLocalImport(json: String, cancellation: CancellationSignal? = null): PreparedUpdate {
        requireEditing()
        cancellation?.throwIfCanceled()
        checkRuleSize(json)
        val imported = AutoSkipRuleParser.parseRules(json, AutoSkipRuleSource.LOCAL, "local")
            .map { it.copy(source = AutoSkipRuleSource.LOCAL, sourceId = "local") }
        cancellation?.throwIfCanceled()
        require(imported.isNotEmpty()) { appContext.getString(R.string.auto_skip_rule_invalid_document) }
        val start = store.read()
        val merged = start.local.associateByTo(linkedMapOf()) { it.id }
        imported.forEach { merged[it.id] = it }
        val next = merged.values.toList()
        val diff = diffRules(start.local, next)
        val preview = AutoSkipUpdateResult(
            success = true,
            message = appContext.getString(R.string.auto_skip_rule_import_confirm),
            added = diff.added,
            changed = diff.changed,
            failed = 0,
            details = appContext.getString(R.string.auto_skip_rule_merge_summary, imported.size, diff.added, diff.changed)
        )
        val overlaps = detectConflicts(start.copy(local = next), 25)
        return PreparedUpdate(preview, overlaps) {
            requireEditing()
            val saved = store.update(expected = start) {
                if (diff.added == 0 && diff.changed == 0) it
                else it.copy(local = next, lastUpdateTime = System.currentTimeMillis())
            }
            if (!saved) {
                AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_rule_stale_preview), 0, 0, 1)
            } else {
                if (diff.added != 0 || diff.changed != 0) {
                    AutoSkipSettings.addEnabledPackages(appContext, packagesForAutoEnable(start.local, imported))
                    SkipPolicy.changed()
                }
                preview.copy(message = appContext.getString(R.string.auto_skip_result_imported, imported.size), details = "")
            }
        }
    }

    fun importLocalRules(json: String): AutoSkipUpdateResult {
        val preview = try {
            prepareLocalImport(json)
        } catch (invalid: IllegalArgumentException) {
            return AutoSkipUpdateResult(false, invalid.message ?: appContext.getString(R.string.auto_skip_import_failed), 0, 0, 1)
        }
        return preview.applyUpdate()
    }

    fun saveLocalRule(json: String, replaceRuleId: String? = null): AutoSkipUpdateResult = synchronized(store) {
        requireEditing()
        checkRuleSize(json)
        val parsed = AutoSkipRuleParser.parseSingleRule(json, AutoSkipRuleSource.LOCAL, "local")
            ?.copy(source = AutoSkipRuleSource.LOCAL, sourceId = "local")
            ?: return AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_no_valid_rule), 0, 0, 1)
        if (!AutoSkipRuleParser.hasExecutableMatcher(parsed)) {
            return AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_rule_needs_matcher), 0, 0, 1)
        }
        val old = store.read().local
        val existed = old.any { it.id == parsed.id || (replaceRuleId != null && it.id == replaceRuleId) }
        val next = old.filterNot { it.id == parsed.id || (replaceRuleId != null && it.id == replaceRuleId) }.toMutableList()
        next.add(parsed)
        saveLocalRules(next.sortedWith(compareByDescending<AutoSkipRule> { it.priority }.thenBy { it.name }))
        AutoSkipSettings.addEnabledPackages(appContext, packageNamesForAutoEnable(listOf(parsed)))
        return AutoSkipUpdateResult(
            success = true,
            message = appContext.getString(if (existed) R.string.auto_skip_result_rule_saved else R.string.auto_skip_result_rule_added),
            added = if (existed) 0 else 1,
            changed = if (existed) 1 else 0,
            failed = 0
        )
    }

    fun deleteLocalRule(ruleId: String): AutoSkipUpdateResult = synchronized(store) {
        requireEditing()
        val old = store.read().local
        val next = old.filterNot { it.id == ruleId }
        if (next.size == old.size) return AutoSkipUpdateResult(false, appContext.getString(R.string.auto_skip_result_rule_not_found), 0, 0, 1)
        saveLocalRules(next)
        return AutoSkipUpdateResult(true, appContext.getString(R.string.auto_skip_result_rule_deleted), 0, 0, 0, removed = 1)
    }

    private fun saveLocalRules(rules: List<AutoSkipRule>) {
        requireEditing()
        store.update { it.copy(local = rules, lastUpdateTime = System.currentTimeMillis()) }
    }

    fun clearSubscriptionCache() {
        store.update { data ->
            data.subscriptions.forEach { (id, rules) -> RuleHistory(appContext, id).save(rules) }
            data.copy(subscriptions = emptyMap(), lastUpdateTime = System.currentTimeMillis())
        }
    }

    private fun snapshot(data: AutoSkipRuleData = store.read()): RuleSnapshot {
        return snapshotCache.getOrBuild(data.generation, data) { buildSnapshot(data) }
    }

    private fun buildSnapshot(data: AutoSkipRuleData): RuleSnapshot {
        val disabled = data.disabled
        val sources = data.sources
        val enabledSourceIds = sources.filter { it.enabled }.map { it.id }.toSet()
        val merged = LinkedHashMap<String, AutoSkipRule>()
        builtinRules().forEach { merged[it.id] = it }
        data.subscriptions
            .filterKeys { sourceId -> enabledSourceIds.contains(sourceId) }
            .values
            .flatten()
            .forEach { merged[it.id] = it }
        data.local.forEach { merged[it.id] = it }
        val orderedRules = merged.values
            .map { rule -> if (disabled.contains(rule.id)) rule.copy(enabled = false) else rule }
            .sortedWith(compareByDescending<AutoSkipRule> { it.priority }.thenBy { it.name })
        return RuleSnapshot(data.generation, orderedRules)
    }

    private class RuleSnapshot(
        val generation: Long,
        val rules: List<AutoSkipRule>
    ) {
        private val globalRules = rules.filter { it.packageName == "*" }
        private val byPackage = rules
            .filter { it.packageName != "*" }
            .groupBy { it.packageName }

        fun rulesForPackage(packageName: String): List<AutoSkipRule> {
            val packageRules = byPackage[packageName].orEmpty()
            if (globalRules.isEmpty()) return packageRules
            if (packageRules.isEmpty()) return globalRules
            return packageRules + globalRules
        }
    }

    private fun downloadRules(source: AutoSkipRuleSourceConfig): AutoSkipRuleParser.ParsedRules {
        requireEditing()
        if (source.url == OFFICIAL_URL) {
            return AutoSkipRuleParser.parseSubscriptionRules(OfficialRules.download(appContext), source.id)
        }
        val connection = (URL(source.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = NETWORK_TIMEOUT_MS
            readTimeout = NETWORK_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json,application/json5,text/plain,*/*")
        }
        return try {
            if (connection.responseCode !in 200..299) error("HTTP ${connection.responseCode}")
            val body = connection.inputStream.use { readRuleText(it) }
            AutoSkipRuleParser.parseSubscriptionRules(body, source.id)
        } finally {
            connection.disconnect()
        }
    }

    private fun diffRules(previous: List<AutoSkipRule>, current: List<AutoSkipRule>): RuleDiff {
        val previousById = previous.associateBy { it.id }
        val currentById = current.associateBy { it.id }
        val previousIds = previousById.keys
        val currentIds = currentById.keys
        val added = currentIds.minus(previousIds).size
        val removed = previousIds.minus(currentIds).size
        val changed = currentIds.intersect(previousIds).count { id -> previousById[id] != currentById[id] }
        return RuleDiff(added, changed, removed)
    }

    private fun packagesForAutoEnable(previous: List<AutoSkipRule>, current: List<AutoSkipRule>): Set<String> {
        val previousById = previous.associateBy { it.id }
        return packageNamesForAutoEnable(current.filter { rule ->
            val old = previousById[rule.id]
            old == null || old.packageName != rule.packageName
        })
    }

    private fun packageNamesForAutoEnable(rules: Iterable<AutoSkipRule>): Set<String> {
        return rules.map { it.packageName.trim() }
            .filter { it.isNotEmpty() && it != "*" && !isSensitivePackage(it) }
            .toSet()
    }

    private fun compactUrl(url: String): String {
        return url.removePrefix("https://").removePrefix("http://").take(80)
    }

    private fun isSensitivePackage(packageName: String): Boolean {
        if (packageName == appContext.packageName) return true
        return SENSITIVE_PACKAGE_KEYWORDS.any { packageName.contains(it, ignoreCase = true) }
    }

    private fun isSensitiveActivity(activity: String?): Boolean {
        val value = activity.orEmpty()
        return SENSITIVE_ACTIVITY_KEYWORDS.any { value.contains(it, ignoreCase = true) }
    }

    private fun builtinRules(): List<AutoSkipRule> {
        // Match the whole control. Music intros, episode controls and "5秒后可跳过" are not skip buttons.
        val space = """[\\s\\u00a0\\u200b\\u3000]{0,4}"""
        val divider = """$space(?:[|｜丨·:：/,，-]$space)?"""
        val timer = """[0-9０-９]{1,2}(?:$space[sS秒])?"""
        val count = """(?:$timer|\\($space$timer$space\\)|（$space$timer$space）|\\[$space$timer$space\\])"""
        val label = """(?:跳$space[过過](?:$space(?:广告|廣告))?|[Ss][Kk][Ii][Pp](?:$space[Aa][Dd][Ss]?)?)"""
        val genericSkipRegex = """^$space(?:(?:广告|廣告)$divider)?(?:$count$divider)?$label(?:$divider$count)?$space$"""
        return listOf(
            AutoSkipRule(
                id = BUILTIN_SKIP_ID,
                name = context.getString(com.hujiayucc.hook.R.string.auto_skip_builtin_top_right_skip),
                enabled = true,
                packageName = "*",
                activity = "*",
                priority = 80,
                cooldownMs = 3000L,
                delayMs = 80L,
                match = AutoSkipMatch(
                    gkdSelectors = listOf(
                        """*[text~="$genericSkipRegex"]""",
                        """*[desc~="$genericSkipRegex"]"""
                    ),
                    visible = true
                ),
                action = AutoSkipAction(tapStrategy = AutoSkipTapStrategy.PROBE),
                source = AutoSkipRuleSource.BUILTIN
            ),
            AutoSkipRule(
                id = "builtin.later.generic",
                name = context.getString(com.hujiayucc.hook.R.string.auto_skip_builtin_later_button),
                enabled = true,
                packageName = "*",
                activity = "*",
                priority = 30,
                cooldownMs = 5000L,
                delayMs = 200L,
                match = AutoSkipMatch(
                    text = listOf("以后再说", "暂不开启", "Not now"),
                    desc = listOf("以后再说", "暂不开启", "Not now"),
                    visible = true
                ),
                action = AutoSkipAction(tapStrategy = AutoSkipTapStrategy.CENTER),
                source = AutoSkipRuleSource.BUILTIN
            ),
            AutoSkipRule(
                id = "builtin.close.top_right",
                name = context.getString(com.hujiayucc.hook.R.string.auto_skip_builtin_top_right_close),
                enabled = true,
                packageName = "*",
                activity = "*",
                priority = 20,
                cooldownMs = 5000L,
                delayMs = 300L,
                match = AutoSkipMatch(
                    text = listOf("关闭", "Close"),
                    desc = listOf("关闭", "Close"),
                    visible = true,
                    region = AutoSkipRegion("top_right")
                ),
                action = AutoSkipAction(tapStrategy = AutoSkipTapStrategy.CENTER),
                source = AutoSkipRuleSource.BUILTIN
            )
        )
    }

    companion object {
        private const val NETWORK_TIMEOUT_MS = 5000
        private val snapshotCache = GenerationCache<RuleSnapshot>()

        internal fun clearMemoryCache() {
            snapshotCache.clear()
        }
        private val SENSITIVE_PACKAGE_KEYWORDS = listOf(
            "bank",
            "pay",
            "wallet",
            "alipay",
            "tencent.mm",
            "installer",
            "packageinstaller",
            "permissioncontroller",
            "shizuku",
            "lspatch",
            "lsposed"
        )
        private val SENSITIVE_ACTIVITY_KEYWORDS = listOf(
            "pay",
            "login",
            "auth",
            "permission",
            "install",
            "captcha",
            "keyboard",
            "password"
        )
    }
}

internal enum class DownloadedRuleRejection {
    EMPTY,
    ABNORMAL_DECREASE
}

internal fun downloadedRuleRejection(previousCount: Int, downloadedCount: Int): DownloadedRuleRejection? {
    if (downloadedCount == 0) return DownloadedRuleRejection.EMPTY
    return DownloadedRuleRejection.ABNORMAL_DECREASE.takeIf {
        previousCount >= 10 && downloadedCount < previousCount / 3
    }
}

internal class SourceUpdateState(
    val oldRules: Map<String, List<AutoSkipRule>>
) {
    val newRules: LinkedHashMap<String, List<AutoSkipRule>> = LinkedHashMap(oldRules)
    val updatedSources: MutableList<AutoSkipRuleSourceConfig> = ArrayList()
    val detailLines: MutableList<String> = ArrayList()
    val packagesToEnable: MutableSet<String> = LinkedHashSet()
    var added: Int = 0
        private set
    var changed: Int = 0
        private set
    var removed: Int = 0
        private set
    var failed: Int = 0
        private set
    var successful: Int = 0
        private set

    val shouldPersistRules: Boolean
        get() = successful > 0

    fun recordDiff(diff: RuleDiff) {
        added += diff.added
        changed += diff.changed
        removed += diff.removed
    }

    fun recordSuccess() {
        successful += 1
    }

    fun recordFailure() {
        failed += 1
    }
}

internal data class RuleDiff(
    val added: Int,
    val changed: Int,
    val removed: Int
)

internal data class AutoSkipRuleViewState(
    val rules: List<AutoSkipRule>,
    val stats: AutoSkipRuleStats,
    val sources: List<AutoSkipRuleSourceConfig>
)

data class AutoSkipRuleStats(
    val total: Int,
    val enabled: Int,
    val builtin: Int,
    val subscription: Int,
    val local: Int,
    val sourceCount: Int,
    val lastUpdateTime: Long
)

data class AutoSkipUpdateResult(
    val success: Boolean,
    val message: String,
    val added: Int,
    val changed: Int,
    val failed: Int,
    val removed: Int = 0,
    val details: String = ""
)
