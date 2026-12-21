package com.hujiayucc.hook.autoskip

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal object AutoSkipRuleParser {
    private const val MAX_PATTERN_LENGTH = 64
    private const val DEFAULT_EXTERNAL_COOLDOWN_MS = 3000L
    private const val MAX_SELECTOR_LENGTH = 4096
    private const val MAX_SELECTORS = 128
    private const val MAX_LABEL_LENGTH = 1024
    private const val MAX_KEY_LENGTH = 512
    private const val MAX_PACKAGE_LENGTH = 255
    private const val MAX_SCOPE_APPS = 2000
    private const val MAX_EXPANDED_RULES = 20_000
    private const val MAX_EXPANDED_CHARACTERS = 4 * 1024 * 1024
    private const val MAX_EXPANDED_ELEMENTS = 200_000
    private const val MAX_ACTIVITY_LENGTH = 4096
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

    data class ParsedRules(val rules: List<AutoSkipRule>, val subscriptionName: String = "")

    fun parseRules(json: String, source: AutoSkipRuleSource, sourceId: String): List<AutoSkipRule> =
        parseDocument(json, source, sourceId).rules

    fun parseSubscriptionRules(json: String, sourceId: String): ParsedRules {
        val parsed = parseDocument(json, AutoSkipRuleSource.SUBSCRIPTION, sourceId)
        return parsed.copy(rules = parsed.rules.map {
            it.copy(source = AutoSkipRuleSource.SUBSCRIPTION, sourceId = sourceId)
        })
    }

    private fun parseDocument(json: String, source: AutoSkipRuleSource, sourceId: String): ParsedRules {
        return runCatching {
            val budget = RuleBudget()
            val parsed = when (val document = AutoSkipJson5.parse(json)) {
                is JSONArray -> ParsedRules(parseRuleArray(document, source, sourceId, budget))
                is JSONObject -> parseRuleContainer(document, source, sourceId, budget)
                else -> ParsedRules(emptyList())
            }
            val valid = parsed.rules.filter { hasExecutableMatcher(it) }
            val unique = valid.distinctBy { it.id }
            if (source == AutoSkipRuleSource.SUBSCRIPTION) require(valid.size == unique.size)
            if (unique.isEmpty()) ParsedRules(emptyList()) else parsed.copy(rules = unique)
        }.getOrDefault(ParsedRules(emptyList()))
    }

    fun parseSingleRule(json: String, source: AutoSkipRuleSource, sourceId: String): AutoSkipRule? {
        return runCatching {
            val obj = AutoSkipJson5.parse(json) as? JSONObject ?: return@runCatching null
            parseRuleObject(obj, "Local", "local", 0, source, sourceId, RuleBudget())
        }.getOrNull()
    }

    private fun parseRuleContainer(obj: JSONObject, source: AutoSkipRuleSource, sourceId: String, budget: RuleBudget): ParsedRules {
        if (obj.optJSONObject("match") != null) {
            return ParsedRules(listOfNotNull(parseRuleObject(obj, "Local", "local", 0, source, sourceId, budget)))
        }
        parseSubscription(obj, source, sourceId, budget)?.let {
            return ParsedRules(it, documentName(obj))
        }
        if (isApplication(obj)) {
            return ParsedRules(parseExternalApps(JSONArray().put(obj), source, sourceId, budget))
        }

        obj.optJSONObject("data")?.let { data ->
            parseSubscription(data, source, sourceId, budget)?.let {
                return ParsedRules(it, documentName(data).ifBlank { documentName(obj) })
            }
            if (isApplication(data)) {
                return ParsedRules(parseExternalApps(JSONArray().put(data), source, sourceId, budget))
            }
            val dataRules = ruleArrayValue(data, "rules") ?: ruleArrayValue(data, "data")
            if (dataRules != null) {
                return ParsedRules(parseRuleArray(dataRules, source, sourceId, budget),
                    documentName(data).ifBlank { documentName(obj) })
            }
        }
        val rules = ruleArrayValue(obj, "rules") ?: ruleArrayValue(obj, "data")
        if (rules != null) {
            return ParsedRules(parseRuleArray(rules, source, sourceId, budget), documentName(obj))
        }
        return ParsedRules(listOfNotNull(parseRuleObject(obj, "Local", "local", 0, source, sourceId, budget)))
    }

    private fun documentName(obj: JSONObject): String {
        if (obj.optJSONObject("match") != null || isApplication(obj) || explicitPackageName(obj) != null) return ""
        return AutoSkipRuleSourceConfig.normalizeName(obj.opt("name"))
    }

    private fun parseSubscription(obj: JSONObject, source: AutoSkipRuleSource, sourceId: String, budget: RuleBudget): List<AutoSkipRule>? {
        val apps = obj.optJSONArray("apps")
        val globals = obj.optJSONArray("globalGroups")
        if (apps == null && globals == null) return null

        val result = ArrayList<AutoSkipRule>()
        if (apps != null) result.addRules(parseExternalApps(apps, source, sourceId, budget))
        if (globals != null) {
            val global = JSONObject()
                .put("packageName", "*")
                .put("name", obj.optString("name", "Global"))
                .put("groups", globals)
            result.addRules(parseExternalApps(JSONArray().put(global), source, sourceId, budget))
        }
        return result
    }

    private fun parseRuleArray(array: JSONArray, source: AutoSkipRuleSource, sourceId: String, budget: RuleBudget): List<AutoSkipRule> {
        require(array.length() <= MAX_EXPANDED_RULES)
        val rules = ArrayList<AutoSkipRule>()
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val native = obj.optJSONObject("match") != null
            val subscription = if (native) null else parseSubscription(obj, source, sourceId, budget)
            when {
                subscription != null -> rules.addRules(subscription)
                !native && isApplication(obj) -> rules.addRules(parseExternalApps(JSONArray().put(obj), source, sourceId, budget))
                else -> parseRuleObject(obj, "Rules", index.toString(), index, source, sourceId, budget)?.let {
                    require(rules.size < MAX_EXPANDED_RULES)
                    rules.add(it)
                }
            }
        }
        return rules
    }

    private fun parseRuleObject(
        obj: JSONObject,
        groupName: String,
        groupKey: String,
        index: Int,
        source: AutoSkipRuleSource,
        sourceId: String,
        budget: RuleBudget
    ): AutoSkipRule? {
        obj.optJSONObject("match")?.let { match ->
            accountNativeMatch(match, budget)
            val id = obj.optString("id")
            val name = obj.optString("name", id)
            val packageName = obj.optString("packageName", "*")
            require(id.length <= MAX_KEY_LENGTH)
            require(name.length <= MAX_LABEL_LENGTH)
            require(packageName.length <= MAX_PACKAGE_LENGTH)
            val ruleSourceId = obj.optString("sourceId", sourceId)
            require(ruleSourceId.length <= MAX_KEY_LENGTH)
            budget.account(listOf(id, name, packageName, ruleSourceId))
            budget.accountActivity(obj.optString("activity", "*"))
            return AutoSkipRule.fromJson(obj, source, sourceId)?.takeIf(::hasExecutableMatcher)
        }
        return parseExternalRuleObject(
            explicitPackageName(obj) ?: "*",
            "External",
            groupName,
            groupKey,
            obj,
            null,
            true,
            null,
            null,
            externalKey(obj).ifBlank { index.toString() },
            source,
            sourceId,
            budget
        )
    }

    private fun accountNativeMatch(match: JSONObject, budget: RuleBudget) {
        val patterns = listOf("text", "desc", "resourceId", "className", "excludeText", "excludeDesc", "excludeResourceId")
        for (key in patterns) {
            val value = match.opt(key)
            require(value !is JSONObject)
            if (value is JSONArray) {
                require(value.length() <= MAX_SELECTORS)
                require((0 until value.length()).none { value.opt(it) is JSONObject || value.opt(it) is JSONArray })
            }
            budget.account(stringValues(match, key))
        }
        val selectors = listOf(
            "gkdSelectors", "selector", "matches", "excludeGkdSelectors", "excludeSelector", "excludeMatches",
            "requiredGkdSelectors", "anyGkdSelectors"
        )
        for (key in selectors) budget.account(selectorField(match, key).orEmpty())
        for (key in listOf("allowedPackages", "excludedPackages")) {
            val packages = selectorField(match, key, maxItems = MAX_SCOPE_APPS * 2).orEmpty()
            require(packages.all { it.length <= MAX_PACKAGE_LENGTH })
            budget.account(packages)
        }
    }

    private fun parseExternalApps(array: JSONArray, source: AutoSkipRuleSource, sourceId: String, budget: RuleBudget): List<AutoSkipRule> {
        val result = ArrayList<AutoSkipRule>()
        for (appIndex in 0 until array.length()) {
            val appObj = array.optJSONObject(appIndex) ?: continue
            val packageName = applicationPackageName(appObj) ?: continue
            val appName = appObj.optString("name", packageName)
            val appEnabled = externalEnabled(appObj, true)
            val appActivity = activityValue(appObj)
            appObj.optJSONArray("globalGroups")?.let { globalGroups ->
                result.addRules(parseExternalGroups("*", appName.ifBlank { "Global" }, globalGroups, appEnabled, appActivity, source, sourceId, budget))
            }
            val groups = appObj.optJSONArray("groups")
            if (groups == null) {
                val appRules = ruleArrayValue(appObj, "rules") ?: ruleArrayValue(appObj, "data") ?: JSONArray().put(appObj)
                result.addRules(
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
                        sourceId,
                        budget
                    )
                )
                continue
            }
            result.addRules(parseExternalGroups(packageName, appName, groups, appEnabled, appActivity, source, sourceId, budget))
        }
        return result
    }

    private fun parseExternalGroups(
        packageName: String,
        appName: String,
        groups: JSONArray,
        appEnabled: Boolean,
        appActivity: String?,
        source: AutoSkipRuleSource,
        sourceId: String,
        budget: RuleBudget
    ): List<AutoSkipRule> {
        require(groups.length() <= MAX_EXPANDED_RULES)
        val keys = externalKeys(groups)
        val result = ArrayList<AutoSkipRule>()
        for (index in 0 until groups.length()) {
            val group = groups.optJSONObject(index) ?: continue
            val rules = ruleArrayValue(group, "rules") ?: JSONArray().put(group)
            result.addRules(
                parseExternalRuleArray(
                    packageName,
                    appName,
                    group.optString("name", "Group $index"),
                    keys[index],
                    rules,
                    group,
                    externalEnabled(group, appEnabled),
                    activityValue(group) ?: appActivity,
                    firstInt(group, "priority", "order"),
                    source,
                    sourceId,
                    budget
                )
            )
        }
        return result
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
        sourceId: String,
        budget: RuleBudget
    ): List<AutoSkipRule> {
        require(rules.length() <= MAX_EXPANDED_RULES)
        val keys = externalKeys(rules)
        val result = ArrayList<AutoSkipRule>()
        for (ruleIndex in 0 until rules.length()) {
            val ruleObj = when (val value = rules.opt(ruleIndex)) {
                is JSONObject -> value
                is String -> JSONObject().put("matches", value)
                is JSONArray -> {
                    if (!(0 until value.length()).all { value.opt(it) is String }) continue
                    JSONObject().put("matches", value)
                }
                else -> continue
            }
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
                keys[ruleIndex],
                source,
                sourceId,
                budget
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
        ruleKey: String,
        source: AutoSkipRuleSource,
        sourceId: String,
        budget: RuleBudget
    ): AutoSkipRule? {
        if (ruleObj.optJSONObject("match") != null) return null
        require(appName.length <= MAX_LABEL_LENGTH)
        require(groupName.length <= MAX_LABEL_LENGTH)
        require(ruleObj.optString("name").length <= MAX_LABEL_LENGTH)
        require(packageName.length <= MAX_PACKAGE_LENGTH)
        require(sourceId.length <= MAX_KEY_LENGTH)
        val scope = if (packageName == "*") globalScope(ruleObj, groupObj) else null
        val match = externalMatch(ruleObj, groupObj, groupName)?.copy(
            allowedPackages = scope?.allowedPackages,
            excludedPackages = scope?.excludedPackages.orEmpty()
        ) ?: return null
        val id = sanitizeRuleId("$sourceId.$packageName.$groupKey.$ruleKey")
        val activity = activityValue(ruleObj)
            ?: inheritedActivity
            ?: "*"
        val name = listOf(appName, groupName, ruleObj.optString("name"))
            .filter { it.isNotBlank() }
            .joinToString(" / ")
            .take(MAX_LABEL_LENGTH)
            .dropLastWhile { it.isHighSurrogate() }
        budget.account(listOf(id, name, packageName, sourceId))
        budget.accountActivity(activity)
        budget.accountMatch(match)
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
            name = name,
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

    private class RuleBudget {
        private var charactersLeft = MAX_EXPANDED_CHARACTERS
        private var elementsLeft = MAX_EXPANDED_ELEMENTS

        fun account(values: List<String>) {
            account(values.sumOf { it.length }, values.size)
        }

        fun accountActivity(activity: String) {
            require(activity.length <= MAX_ACTIVITY_LENGTH)
            val activityCount = activity.count { it in ",|;\n" } + 1
            require(activityCount <= MAX_SELECTORS)
            account(activity.length, activityCount)
        }

        fun accountMatch(match: AutoSkipMatch) {
            for (values in listOf(
                match.text, match.desc, match.resourceId, match.className,
                match.excludeText, match.excludeDesc, match.excludeResourceId,
                match.gkdSelectors, match.excludeGkdSelectors, match.requiredGkdSelectors, match.anyGkdSelectors,
                match.allowedPackages.orEmpty(), match.excludedPackages
            )) {
                account(values)
            }
        }

        private fun account(characters: Int, elements: Int) {
            require(characters <= charactersLeft && elements <= elementsLeft) { "Expanded rule document is too large" }
            charactersLeft -= characters
            elementsLeft -= elements
        }
    }

    private data class GlobalScope(
        val allowedPackages: List<String>?,
        val excludedPackages: List<String>
    )

    private fun globalScope(rule: JSONObject, group: JSONObject?): GlobalScope {
        val groupApps = group?.let(::globalAppArray)
        val ruleApps = globalAppArray(rule)
        val groupPackages = groupApps?.let(::globalAppPackages)
        val rulePackages = if (ruleApps === groupApps) groupPackages else ruleApps?.let(::globalAppPackages)
        val groupAllowed = groupPackages?.first.orEmpty().takeIf { group?.let(::restrictsApps) == true }
        val ruleAllowed = (rulePackages ?: groupPackages)?.first.orEmpty().takeIf { restrictsApps(rule) }
        val excluded = groupPackages?.second.orEmpty() + rulePackages?.second.orEmpty()
        val allowed = when {
            groupAllowed == null -> ruleAllowed
            ruleAllowed == null -> groupAllowed
            else -> groupAllowed.intersect(ruleAllowed)
        }
        return GlobalScope(allowed?.filterNot { it in excluded }, excluded.toList())
    }

    private fun restrictsApps(obj: JSONObject): Boolean =
        !obj.isNull("matchAnyApp") && !obj.optBoolean("matchAnyApp", false)

    private fun globalAppArray(obj: JSONObject): JSONArray? =
        if (obj.isNull("apps")) null else requireNotNull(obj.optJSONArray("apps"))

    private fun globalAppPackages(apps: JSONArray): Pair<Set<String>, Set<String>> {
        require(apps.length() <= MAX_SCOPE_APPS)
        val included = linkedSetOf<String>()
        val excluded = linkedSetOf<String>()
        for (index in 0 until apps.length()) {
            val app = apps.optJSONObject(index) ?: continue
            val id = applicationPackageName(app) ?: continue
            if (id == "*") continue
            require(id.length <= MAX_PACKAGE_LENGTH)
            val constrained = app.keys().asSequence().any { key ->
                !app.isNull(key) && (key.contains("activity", ignoreCase = true) || key.contains("version", ignoreCase = true))
            }
            if (constrained || !externalEnabled(app, true)) excluded.add(id) else included.add(id)
        }
        return included to excluded
    }

    private fun externalMatch(ruleObj: JSONObject, groupObj: JSONObject?, groupName: String): AutoSkipMatch? {
        val matches = selectorField(ruleObj, "matches") ?: groupObj?.let { selectorField(it, "matches") }.orEmpty()
        val anyMatches = selectorField(ruleObj, "anyMatches") ?: groupObj?.let { selectorField(it, "anyMatches") }.orEmpty()
        val excludeGkdSelectors = listOf(ruleObj, groupObj).filterNotNull().distinct().flatMap { obj ->
            listOf("excludeMatches", "excludeAllMatches", "excludeSelector").flatMap { selectorField(obj, it).orEmpty() }
        }.distinct()
        require(excludeGkdSelectors.size <= MAX_SELECTORS)
        val ruleSelectorText = selectorText(ruleObj)
        val groupSelectorText = groupObj?.let(::selectorText).orEmpty()
        val combinedSelectorText = listOf(groupSelectorText, ruleSelectorText).filter { it.isNotBlank() }.joinToString("\n")
        if (matches.isNotEmpty() || anyMatches.isNotEmpty()) {
            val region = externalRegion(ruleObj, groupObj, (matches + anyMatches).joinToString("\n"), groupName)
            return AutoSkipMatch(
                gkdSelectors = if (matches.isNotEmpty()) listOf(matches.last()) else anyMatches,
                requiredGkdSelectors = if (matches.isNotEmpty()) matches.dropLast(1) else emptyList(),
                anyGkdSelectors = if (matches.isNotEmpty()) anyMatches else emptyList(),
                excludeGkdSelectors = excludeGkdSelectors,
                region = region
            )
        }
        val region = externalRegion(ruleObj, groupObj, combinedSelectorText, groupName)
        val ruleSelectors = selectorValues(ruleObj) + quickFindSelectors(ruleObj)
        val gkdSelectors = cleanSelectors(ruleSelectors.ifEmpty {
            groupObj?.let { selectorValues(it) + quickFindSelectors(it) }.orEmpty()
        })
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

    private fun explicitPackageName(obj: JSONObject): String? =
        (obj.opt("packageName") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (obj.opt("pkg") as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun applicationPackageName(obj: JSONObject): String? =
        explicitPackageName(obj) ?: (obj.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun isApplication(obj: JSONObject): Boolean {
        if (obj.has("groups")) return true
        if (!obj.has("rules") && !obj.has("data")) return false
        val id = (obj.opt("id") as? String)?.trim().orEmpty()
        return explicitPackageName(obj) != null || id == "android" || '.' in id
    }

    private fun ruleArrayValue(obj: JSONObject, key: String): JSONArray? {
        return when (val value = obj.opt(key)) {
            is JSONArray -> value
            is JSONObject -> JSONArray().put(value)
            is String -> if (key == "rules") JSONArray().put(value) else null
            else -> null
        }
    }

    private fun selectorField(obj: JSONObject, key: String, maxItems: Int = MAX_SELECTORS): List<String>? {
        if (obj.isNull(key)) return null
        return when (val value = obj.opt(key)) {
            is String -> listOf(checkedSelector(value))
            is JSONArray -> {
                require(value.length() <= maxItems)
                List(value.length()) { index -> checkedSelector(value.opt(index)) }
            }
            else -> throw IllegalArgumentException("Expected a selector or array of selectors")
        }
    }

    private fun checkedSelector(value: Any?): String {
        require(value is String && value.length <= MAX_SELECTOR_LENGTH && value.isNotBlank())
        return value.trim()
    }

    private fun selectorValues(obj: JSONObject): List<String> {
        return listOf("selector", "match")
            .flatMap { key -> stringValues(obj, key) }
            .filter(::looksLikeGkdSelector)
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
            "quickFind",
            "selector",
            "match"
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
                require(value.length() <= MAX_SELECTORS)
                val result = ArrayList<String>()
                for (index in 0 until value.length()) {
                    val item = value.opt(index)
                    when (item) {
                        is String -> {
                            require(item.length <= MAX_SELECTOR_LENGTH)
                            result.add(item)
                        }
                        is Number -> result.add(item.toString())
                        is Boolean -> result.add(item.toString())
                    }
                }
                result
            }
            is String -> {
                require(value.length <= MAX_SELECTOR_LENGTH)
                listOf(value)
            }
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

    private fun externalKey(obj: JSONObject): String =
        obj.optString("key").ifBlank { obj.optString("id") }.also { require(it.length <= MAX_KEY_LENGTH) }

    private fun MutableList<AutoSkipRule>.addRules(rules: List<AutoSkipRule>) {
        require(size + rules.size <= MAX_EXPANDED_RULES)
        addAll(rules)
    }

    private fun externalKeys(items: JSONArray): List<String> {
        val keys = List(items.length()) { index ->
            items.optJSONObject(index)?.let(::externalKey).orEmpty()
        }
        val reserved = keys.asSequence().filter { it.isNotBlank() }.map(::normalizeRuleId).toMutableSet()
        // Start replacement IDs beyond the original index range.
        var nextIndex = keys.size
        return keys.mapIndexed { index, key ->
            if (key.isNotBlank()) return@mapIndexed key
            val fallback = index.toString()
            if (fallback !in reserved) return@mapIndexed fallback
            var replacement: String
            do {
                replacement = (nextIndex++).toString()
            } while (!reserved.add(replacement))
            replacement
        }
    }

    private fun normalizeRuleId(value: String): String {
        return value.replace(SANITIZE_RULE_ID_INVALID_REGEX, ".")
            .replace(SANITIZE_RULE_ID_DOTS_REGEX, ".")
            .trim('.')
    }

    private fun sanitizeRuleId(value: String): String =
        normalizeRuleId(value).take(160).ifBlank { "rule.${System.currentTimeMillis()}" }

    fun hasExecutableMatcher(rule: AutoSkipRule): Boolean {
        return rule.match.text.isNotEmpty() ||
            rule.match.desc.isNotEmpty() ||
            rule.match.resourceId.isNotEmpty() ||
            rule.match.className.isNotEmpty() ||
            rule.match.gkdSelectors.isNotEmpty()
    }

}
