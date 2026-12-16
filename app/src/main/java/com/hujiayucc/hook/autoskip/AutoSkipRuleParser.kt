package com.hujiayucc.hook.autoskip

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal object AutoSkipRuleParser {
    private const val MAX_PATTERN_LENGTH = 64
    private const val DEFAULT_EXTERNAL_COOLDOWN_MS = 3000L
    private const val MAX_SELECTOR_LENGTH = 512
    private val SANITIZE_RULE_ID_INVALID_REGEX = Regex("[^A-Za-z0-9_.-]")
    private val SANITIZE_RULE_ID_DOTS_REGEX = Regex("\\.+")
    private val GKD_CLASS_SELECTOR_REGEX = Regex("""@?\*|@?[A-Za-z_][A-Za-z0-9_$.]*""")
    private val TEXT_SELECTOR_REGEX = Regex("""(?:text|textMatches|textStartsWith|textEndsWith)\s*(?:==|=|\*=|\^=|~=)?\s*[\"']([^\"']{1,64})[\"']""", RegexOption.IGNORE_CASE)
    private val DESC_SELECTOR_REGEX = Regex("""(?:desc|description|contentDescription)\s*(?:==|=|\*=|\^=|~=)?\s*[\"']([^\"']{1,64})[\"']""", RegexOption.IGNORE_CASE)
    private val ID_SELECTOR_REGEX = Regex("""(?:id|vid|resourceId)\s*(?:==|=|\*=|\^=|~=)?\s*[\"']([^\"']{1,96})[\"']""", RegexOption.IGNORE_CASE)
    private val CLASS_SELECTOR_REGEX = Regex("""(?:className|class|nodeClass)\s*(?:==|=|\*=|\^=|~=)?\s*[\"']([^\"']{1,96})[\"']""", RegexOption.IGNORE_CASE)
    private val SAFE_SELECTOR_KEYWORDS = listOf(
        "跳过",
        "跳过广告",
        "关闭",
        "以后再说",
        "暂不开启",
        "暂不",
        "Skip",
        "Close",
        "Not now"
    )

    fun parseRules(json: String, source: AutoSkipRuleSource, sourceId: String): List<AutoSkipRule> {
        val trimmed = AutoSkipJson5.normalize(json.trim())
        if (trimmed.isBlank()) return emptyList()
        return runCatching {
            val parsed = when {
                trimmed.startsWith("[") -> parseRuleArray(JSONArray(trimmed), source, sourceId)
                else -> parseRuleContainer(JSONObject(trimmed), source, sourceId)
            }
            val valid = parsed.filter { hasExecutableMatcher(it) }
            val unique = valid.distinctBy { it.id }
            if (source == AutoSkipRuleSource.SUBSCRIPTION) require(valid.size == unique.size)
            unique
        }.getOrDefault(emptyList())
    }

    fun parseSingleRule(json: String, source: AutoSkipRuleSource, sourceId: String): AutoSkipRule? {
        val trimmed = AutoSkipJson5.normalize(json.trim())
        if (trimmed.isBlank()) return null
        return runCatching {
            val obj = JSONObject(trimmed)
            AutoSkipRule.fromJson(obj, source, sourceId)
                ?: parseExternalRuleObject("*", "External", "Local", "local", obj, null, true, null, null, 0, source, sourceId)
        }.getOrNull()
    }

    private fun parseRuleContainer(obj: JSONObject, source: AutoSkipRuleSource, sourceId: String): List<AutoSkipRule> {
        obj.optJSONArray("apps")?.let { apps ->
            val result = ArrayList<AutoSkipRule>()
            result.addAll(parseExternalApps(apps, source, sourceId))
            obj.optJSONArray("globalGroups")?.let { globalGroups ->
                val globalObj = JSONObject().apply {
                    put("name", obj.optString("name", "Global"))
                    put("groups", globalGroups)
                }
                result.addAll(parseExternalApps(JSONArray().put(globalObj), source, sourceId))
            }
            return result
        }
        if (obj.has("groups") || obj.has("globalGroups") || ((obj.has("packageName") || obj.has("pkg") || obj.optString("id").contains('.')) && (obj.has("rules") || obj.has("data")))) {
            return parseExternalApps(JSONArray().put(obj), source, sourceId)
        }
        obj.optJSONObject("data")?.let { data ->
            data.optJSONArray("apps")?.let { return parseExternalApps(it, source, sourceId) }
            ruleArrayValue(data, "rules")?.let { return parseRuleArray(it, source, sourceId) }
            data.optJSONArray("groups")?.let { return parseExternalApps(JSONArray().put(data), source, sourceId) }
            ruleArrayValue(data, "data")?.let { return parseRuleArray(it, source, sourceId) }
        }
        ruleArrayValue(obj, "rules")?.let { return parseRuleArray(it, source, sourceId) }
        ruleArrayValue(obj, "data")?.let { return parseRuleArray(it, source, sourceId) }
        return listOfNotNull(AutoSkipRule.fromJson(obj, source, sourceId))
    }

    private fun parseRuleArray(array: JSONArray, source: AutoSkipRuleSource, sourceId: String): List<AutoSkipRule> {
        val rules = ArrayList<AutoSkipRule>()
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            if (obj.has("groups") || obj.has("globalGroups") || ((obj.has("packageName") || obj.has("pkg") || obj.optString("id").contains('.')) && (obj.has("rules") || obj.has("data")))) {
                rules.addAll(parseExternalApps(JSONArray().put(obj), source, sourceId))
                continue
            }
            val direct = AutoSkipRule.fromJson(obj, source, sourceId)
            if (direct != null && hasExecutableMatcher(direct)) {
                rules.add(direct)
            } else {
                parseExternalRuleObject("*", "External", "Rules", index.toString(), obj, null, true, null, null, index, source, sourceId)?.let { rules.add(it) }
            }
        }
        return rules
    }

    private fun parseExternalApps(array: JSONArray, source: AutoSkipRuleSource, sourceId: String): List<AutoSkipRule> {
        val result = ArrayList<AutoSkipRule>()
        for (appIndex in 0 until array.length()) {
            val appObj = array.optJSONObject(appIndex) ?: continue
            val packageName = packageNameValue(appObj)
            val appName = appObj.optString("name", packageName)
            val appEnabled = externalEnabled(appObj, true)
            val appActivity = activityValue(appObj)
            appObj.optJSONArray("globalGroups")?.let { globalGroups ->
                for (groupIndex in 0 until globalGroups.length()) {
                    val group = globalGroups.optJSONObject(groupIndex) ?: continue
                    result.addAll(parseExternalGroup("*", appName.ifBlank { "Global" }, group, groupIndex, appEnabled, appActivity, source, sourceId))
                }
            }
            val groups = appObj.optJSONArray("groups")
            if (groups == null) {
                val appRules = ruleArrayValue(appObj, "rules") ?: ruleArrayValue(appObj, "data") ?: JSONArray().put(appObj)
                result.addAll(
                    parseExternalRuleArray(
                        packageName,
                        appName,
                        "Rules",
                        appIndex.toString(),
                        appRules,
                        appObj,
                        appEnabled,
                        appActivity,
                        firstInt(appObj, "priority", "order"),
                        source,
                        sourceId
                    )
                )
                continue
            }
            for (groupIndex in 0 until groups.length()) {
                val group = groups.optJSONObject(groupIndex) ?: continue
                result.addAll(parseExternalGroup(packageName, appName, group, groupIndex, appEnabled, appActivity, source, sourceId))
            }
        }
        return result
    }

    private fun parseExternalGroup(
        packageName: String,
        appName: String,
        group: JSONObject,
        groupIndex: Int,
        appEnabled: Boolean,
        appActivity: String?,
        source: AutoSkipRuleSource,
        sourceId: String
    ): List<AutoSkipRule> {
        val groupName = group.optString("name", "Group $groupIndex")
        val groupKey = group.optString("key")
            .ifBlank { group.optString("id") }
            .ifBlank { groupIndex.toString() }
        val groupRules = ruleArrayValue(group, "rules") ?: JSONArray().put(group)
        return parseExternalRuleArray(
            packageName,
            appName,
            groupName,
            groupKey,
            groupRules,
            group,
            externalEnabled(group, appEnabled),
            activityValue(group) ?: appActivity,
            firstInt(group, "priority", "order"),
            source,
            sourceId
        )
    }

    private fun parseExternalRuleArray(
        packageName: String,
        appName: String,
        groupName: String,
        groupKey: String,
        rules: JSONArray,
        groupObj: JSONObject?,
        inheritedEnabled: Boolean,
        inheritedActivity: String?,
        inheritedPriority: Int?,
        source: AutoSkipRuleSource,
        sourceId: String
    ): List<AutoSkipRule> {
        val result = ArrayList<AutoSkipRule>()
        for (ruleIndex in 0 until rules.length()) {
            val ruleObj = rules.optJSONObject(ruleIndex) ?: continue
            parseExternalRuleObject(
                packageName,
                appName,
                groupName,
                groupKey,
                ruleObj,
                groupObj,
                inheritedEnabled,
                inheritedActivity,
                inheritedPriority,
                ruleIndex,
                source,
                sourceId
            )?.let { result.add(it) }
        }
        return result
    }

    private fun parseExternalRuleObject(
        packageName: String,
        appName: String,
        groupName: String,
        groupKey: String,
        ruleObj: JSONObject,
        groupObj: JSONObject?,
        inheritedEnabled: Boolean,
        inheritedActivity: String?,
        inheritedPriority: Int?,
        ruleIndex: Int,
        source: AutoSkipRuleSource,
        sourceId: String
    ): AutoSkipRule? {
        val match = externalMatch(ruleObj, groupObj, groupName) ?: return null
        val rawRuleKey = ruleObj.optString("key")
            .ifBlank { ruleObj.optString("id") }
            .ifBlank { ruleIndex.toString() }
        val id = sanitizeRuleId("$sourceId.$packageName.$groupKey.$rawRuleKey")
        val activity = activityValue(ruleObj)
            ?: inheritedActivity
            ?: "*"
        val priority = firstInt(ruleObj, "priority", "order")
            ?: inheritedPriority
            ?: when {
                groupName.contains("开屏") || groupName.contains("广告") || groupName.contains("skip", ignoreCase = true) -> 60
                else -> 40
            }
        val delayMs = firstLong(ruleObj, "delayMs", "actionDelay", "delay")
            ?: groupObj?.let { firstLong(it, "delayMs", "actionDelay", "delay") }
            ?: 0L
        return AutoSkipRule(
            id = id,
            name = listOf(appName, groupName, ruleObj.optString("name")).filter { it.isNotBlank() }.joinToString(" / "),
            enabled = externalEnabled(ruleObj, inheritedEnabled),
            packageName = packageName.ifBlank { "*" },
            activity = activity,
            priority = priority,
            cooldownMs = (firstLong(ruleObj, "cooldownMs", "actionCd", "cd")
                ?: groupObj?.let { firstLong(it, "cooldownMs", "actionCd", "cd") }
                ?: DEFAULT_EXTERNAL_COOLDOWN_MS).coerceAtLeast(500L),
            delayMs = delayMs.coerceIn(0L, 5000L),
            match = match,
            action = externalAction(ruleObj, match.region),
            source = source,
            sourceId = sourceId
        )
    }

    private fun externalMatch(ruleObj: JSONObject, groupObj: JSONObject?, groupName: String): AutoSkipMatch? {
        val ruleSelectorValues = selectorValues(ruleObj) + quickFindSelectors(ruleObj)
        val groupSelectorValues = groupObj?.let { selectorValues(it) + quickFindSelectors(it) }.orEmpty()
        val gkdSelectors = cleanSelectors(ruleSelectorValues.ifEmpty { groupSelectorValues })
        val ruleSelectorText = selectorText(ruleObj)
        val groupSelectorText = groupObj?.let { selectorText(it) }.orEmpty()
        val combinedSelectorText = listOf(groupSelectorText, ruleSelectorText).filter { it.isNotBlank() }.joinToString("\n")
        val text = cleanPatterns(
            directPatternValues(ruleObj, "text", "texts", "quickFind") +
                extractSelectorValues(combinedSelectorText, TEXT_SELECTOR_REGEX) +
                safeKeywords(combinedSelectorText)
        ).ifEmpty {
            groupObj?.let {
                cleanPatterns(
                    directPatternValues(it, "text", "texts") +
                        extractSelectorValues(groupSelectorText, TEXT_SELECTOR_REGEX) +
                        safeKeywords(groupSelectorText)
                )
            }.orEmpty()
        }
        val desc = cleanPatterns(
            directPatternValues(ruleObj, "desc", "descs", "description", "contentDescription") +
                extractSelectorValues(combinedSelectorText, DESC_SELECTOR_REGEX)
        ).ifEmpty {
            groupObj?.let {
                cleanPatterns(directPatternValues(it, "desc", "descs", "description", "contentDescription") + extractSelectorValues(groupSelectorText, DESC_SELECTOR_REGEX))
            }.orEmpty()
        }
        val resourceId = cleanPatterns(
            directPatternValues(ruleObj, "resourceId", "resourceIds", "viewId", "vid") +
                extractSelectorValues(combinedSelectorText, ID_SELECTOR_REGEX)
        ).ifEmpty {
            groupObj?.let {
                cleanPatterns(directPatternValues(it, "resourceId", "resourceIds", "viewId", "vid") + extractSelectorValues(groupSelectorText, ID_SELECTOR_REGEX))
            }.orEmpty()
        }
        val className = cleanPatterns(
            directPatternValues(ruleObj, "className", "classNames", "nodeClass") +
                extractSelectorValues(combinedSelectorText, CLASS_SELECTOR_REGEX)
        )
        if (text.isEmpty() && desc.isEmpty() && resourceId.isEmpty() && className.isEmpty() && gkdSelectors.isEmpty()) return null
        val excludeText = cleanPatterns(excludePatternValues(ruleObj, groupObj, TEXT_SELECTOR_REGEX, "excludeText", "excludeTexts"))
        val excludeDesc = cleanPatterns(excludePatternValues(ruleObj, groupObj, DESC_SELECTOR_REGEX, "excludeDesc", "excludeDescription"))
        val excludeResourceId = cleanPatterns(excludePatternValues(ruleObj, groupObj, ID_SELECTOR_REGEX, "excludeResourceId", "excludeResourceIds"))
        val excludeGkdSelectors = cleanSelectors(listOf(ruleObj, groupObj).filterNotNull().flatMap { obj -> stringValues(obj, "excludeMatches") + stringValues(obj, "excludeSelector") })
        val region = externalRegion(ruleObj, groupObj, combinedSelectorText, groupName)
        return AutoSkipMatch(
            text = text,
            desc = desc,
            resourceId = resourceId,
            className = className,
            excludeText = excludeText,
            excludeDesc = excludeDesc,
            excludeResourceId = excludeResourceId,
            gkdSelectors = gkdSelectors,
            excludeGkdSelectors = excludeGkdSelectors,
            visible = true,
            region = region
        )
    }

    private fun directPatternValues(obj: JSONObject, vararg keys: String): List<String> {
        return keys.flatMap { stringValues(obj, it) }
    }

    private fun packageNameValue(obj: JSONObject): String {
        val explicit = obj.optString("packageName")
            .ifBlank { obj.optString("pkg") }
        if (explicit.isNotBlank()) return explicit
        val id = obj.optString("id")
        return if (id.contains('.')) id else "*"
    }

    private fun ruleArrayValue(obj: JSONObject, key: String): JSONArray? {
        val value = obj.opt(key) ?: return null
        return when (value) {
            is JSONArray -> value
            is JSONObject -> JSONArray().put(value)
            else -> null
        }
    }

    private fun selectorValues(obj: JSONObject): List<String> {
        return listOf("matches", "selector", "match")
            .flatMap { key -> stringValues(obj, key) }
            .map { it.trim() }
            .filter { looksLikeGkdSelector(it) }
    }

    private fun quickFindSelectors(obj: JSONObject): List<String> {
        return stringValues(obj, "quickFind")
            .map { it.trim() }
            .filter { it.isNotBlank() && it.length <= MAX_PATTERN_LENGTH }
            .map { value ->
                val escaped = selectorLiteral(value)
                if (value.contains(':') || value.contains('/')) {
                    "([id*=\"$escaped\"]) || ([vid=\"$escaped\"])"
                } else {
                    "([text*=\"$escaped\"]) || ([desc*=\"$escaped\"]) || ([id*=\"$escaped\"]) || ([vid=\"$escaped\"])"
                }
            }
    }

    private fun selectorLiteral(value: String): String {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
    }

    private fun selectorText(obj: JSONObject): String {
        return listOf(
            "matches",
            "quickFind",
            "selector",
            "match",
            "action",
            "preKeys"
        ).flatMap { stringValues(obj, it) }.joinToString("\n")
    }

    private fun looksLikeGkdSelector(value: String): Boolean {
        val text = value.trim()
        if (text.length > MAX_SELECTOR_LENGTH || text.startsWith("{") || text.startsWith("[{") || text.startsWith("[\"")) return false
        return text.contains('[') ||
            text.contains(" > ") ||
            text.contains(" < ") ||
            text.contains(" << ") ||
            text.contains(" + ") ||
            text.contains(" - ") ||
            text.startsWith("@") ||
            GKD_CLASS_SELECTOR_REGEX.matches(text)
    }

    private fun stringValues(obj: JSONObject, key: String): List<String> {
        val value = obj.opt(key) ?: return emptyList()
        return when (value) {
            is JSONArray -> {
                val result = ArrayList<String>()
                for (index in 0 until value.length()) {
                    val item = value.opt(index)
                    when (item) {
                        is String -> result.add(item)
                        is Number -> result.add(item.toString())
                        is Boolean -> result.add(item.toString())
                        is JSONObject -> result.add(item.toString())
                    }
                }
                result
            }
            is JSONObject -> listOf(value.toString())
            is String -> listOf(value)
            is Number -> listOf(value.toString())
            is Boolean -> listOf(value.toString())
            else -> emptyList()
        }
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String? {
        keys.forEach { key ->
            stringValues(obj, key).firstOrNull { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun activityValue(obj: JSONObject): String? {
        return listOf("activityIds", "activityId", "activity", "activityName")
            .flatMap { key -> stringValues(obj, key) }
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "[]" }
            .distinct()
            .joinToString(",")
            .takeIf { it.isNotBlank() }
    }

    private fun firstInt(obj: JSONObject, vararg keys: String): Int? {
        keys.forEach { key ->
            if (!obj.has(key)) return@forEach
            val value = obj.opt(key)
            when (value) {
                is Number -> return value.toInt()
                is String -> value.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun firstLong(obj: JSONObject, vararg keys: String): Long? {
        keys.forEach { key ->
            if (!obj.has(key)) return@forEach
            val value = obj.opt(key)
            when (value) {
                is Number -> return value.toLong()
                is String -> value.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun externalEnabled(obj: JSONObject, fallback: Boolean): Boolean {
        return when {
            obj.has("enabled") -> obj.optBoolean("enabled", fallback)
            obj.has("enable") -> obj.optBoolean("enable", fallback)
            obj.has("disabled") -> !obj.optBoolean("disabled", !fallback)
            else -> fallback
        }
    }

    private fun externalAction(ruleObj: JSONObject, region: AutoSkipRegion?): AutoSkipAction {
        val text = listOf("action", "position", "tap", "click", "actionMaximum").flatMap { stringValues(ruleObj, it) }.joinToString("\n")
        val strategy = when {
            text.contains("top_right", ignoreCase = true) || region?.name.equals("top_right", ignoreCase = true) -> AutoSkipTapStrategy.TOP_RIGHT
            text.contains("bottom_right", ignoreCase = true) || region?.name.equals("bottom_right", ignoreCase = true) -> AutoSkipTapStrategy.BOTTOM_RIGHT
            text.contains("center", ignoreCase = true) -> AutoSkipTapStrategy.CENTER
            else -> AutoSkipTapStrategy.PROBE
        }
        return AutoSkipAction(tapStrategy = strategy)
    }

    private fun excludePatternValues(ruleObj: JSONObject, groupObj: JSONObject?, regex: Regex, vararg directKeys: String): List<String> {
        val direct = directKeys.flatMap { key -> directPatternValues(ruleObj, key) }
        val groupDirect = groupObj?.let { group -> directKeys.flatMap { key -> directPatternValues(group, key) } }.orEmpty()
        val selectorValues = listOf(ruleObj, groupObj).filterNotNull()
            .flatMap { obj -> stringValues(obj, "excludeMatches") + stringValues(obj, "excludeSelector") }
            .flatMap { selector -> extractSelectorValues(selector, regex) }
        return direct + groupDirect + selectorValues
    }

    private fun externalRegion(ruleObj: JSONObject, groupObj: JSONObject?, selectorText: String, groupName: String): AutoSkipRegion? {
        val explicit = firstString(ruleObj, "region", "bounds") ?: groupObj?.let { firstString(it, "region", "bounds") }
        val value = explicit.orEmpty()
        return when {
            value.contains("top", ignoreCase = true) && value.contains("right", ignoreCase = true) -> AutoSkipRegion("top_right")
            value.contains("bottom", ignoreCase = true) && value.contains("right", ignoreCase = true) -> AutoSkipRegion("bottom_right")
            value.equals("top", ignoreCase = true) || value.contains("top", ignoreCase = true) -> AutoSkipRegion("top")
            value.equals("bottom", ignoreCase = true) || value.contains("bottom", ignoreCase = true) -> AutoSkipRegion("bottom")
            selectorText.contains("top_right", ignoreCase = true) || selectorText.contains("top-right", ignoreCase = true) || groupName.contains("开屏") -> AutoSkipRegion("top_right")
            selectorText.contains("bottom_right", ignoreCase = true) || selectorText.contains("bottom-right", ignoreCase = true) -> AutoSkipRegion("bottom_right")
            else -> null
        }
    }

    private fun extractSelectorValues(selector: String, regex: Regex): List<String> {
        if (selector.isBlank()) return emptyList()
        return regex.findAll(selector).map { it.groupValues[1] }.toList()
    }

    private fun safeKeywords(selector: String): List<String> {
        if (selector.isBlank()) return emptyList()
        return SAFE_SELECTOR_KEYWORDS.filter { selector.contains(it, ignoreCase = true) }
    }

    private fun cleanSelectors(values: List<String>): List<String> {
        return values.map { it.trim() }
            .filter { it.isNotBlank() && it.length <= MAX_SELECTOR_LENGTH }
            .filter { looksLikeGkdSelector(it) }
            .distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun cleanPatterns(values: List<String>): List<String> {
        return values.map { it.trim().trim('"', '\'', '`') }
            .filter { it.isNotBlank() && it.length <= MAX_PATTERN_LENGTH }
            .distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun sanitizeRuleId(value: String): String {
        return value.replace(SANITIZE_RULE_ID_INVALID_REGEX, ".")
            .replace(SANITIZE_RULE_ID_DOTS_REGEX, ".")
            .trim('.')
            .take(160)
            .ifBlank { "rule.${System.currentTimeMillis()}" }
    }

    fun hasExecutableMatcher(rule: AutoSkipRule): Boolean {
        return rule.match.text.isNotEmpty() ||
            rule.match.desc.isNotEmpty() ||
            rule.match.resourceId.isNotEmpty() ||
            rule.match.className.isNotEmpty() ||
            rule.match.gkdSelectors.isNotEmpty()
    }

}
