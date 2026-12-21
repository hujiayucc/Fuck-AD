package com.hujiayucc.hook.autoskip

import android.graphics.Point
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

class AutoSkipRuleMatcher(
    private val screenWidth: Int,
    private val screenHeight: Int
) {
    private val legacyGkdMatcher = GkdSelectorMatcher(screenWidth, screenHeight)
    private val gkdMatcher = GkdOfficialSelectorMatcher(screenWidth, screenHeight, legacyGkdMatcher)
    private val tapPointResolver = AutoSkipTapPointResolver(screenWidth, screenHeight)

    /** Apply the same constraints on discovery, after the delay, and before every attempt. */
    internal fun findWindowMatch(
        window: AutoSkipWindow,
        root: AccessibilityNodeInfo,
        rules: List<AutoSkipRule>
    ): AutoSkipMatchResult? {
        val match = findMatch(root, rules) ?: return null
        if (!isKaraokeSplash(window.packageName, window.activity)) return match
        val node = match.node
        val box = node.boundsInScreen()
        // The label inside the skip pill is not clickable. Use its own bounds, never the ad card.
        return match.takeIf {
            match.rule.isBuiltinSkip && node.isVisibleToUser && node.isEnabled &&
                node.packageName?.toString() == window.packageName && node.windowId == window.id &&
                box.width() <= screenWidth * 0.4f && box.height() <= screenHeight * 0.15f &&
                box.centerX() > screenWidth * 0.55f && box.centerY() < screenHeight * 0.3f
        }
    }

    fun findMatch(root: AccessibilityNodeInfo, rules: List<AutoSkipRule>): AutoSkipMatchResult? {
        val selectorSnapshot = gkdMatcher.snapshot(root)
        val packageName = root.packageName?.toString()
        var nodeSnapshot: AutoSkipNodeSnapshot? = null
        rules.forEach { rule ->
            if (!rule.match.allowsPackage(packageName)) return@forEach
            findGkdMatchingNode(root, selectorSnapshot, rule)?.let { selectorMatch ->
                if (selectorMatch.node != null) {
                    // A splash button can sit inside a larger clickable ad. Do not probe the card.
                    val target = AccessibilityTapNode(selectorMatch.node, targetOnly = rule.isBuiltinSkip)
                    val points = tapPointResolver.resolve(target, rule.action.toTapRequest())
                        .map { point -> Point(point.x, point.y) }
                    if (points.isNotEmpty()) return AutoSkipMatchResult(rule, selectorMatch.node, points)
                }
                if (selectorMatch.attempted) return@forEach
            }
            val snapshot = nodeSnapshot ?: AutoSkipNodeSnapshot(root).also { nodeSnapshot = it }
            findMatchingNode(snapshot, rule)?.let { ref ->
                val points = tapPointResolver.resolve(ref, rule.action.toTapRequest())
                    .map { point -> Point(point.x, point.y) }
                if (points.isNotEmpty()) return AutoSkipMatchResult(rule, ref.node, points)
            }
        }
        return null
    }

    /** Verification checks the target itself, without resolving another tap point. */
    fun targetVisible(root: AccessibilityNodeInfo, rule: AutoSkipRule): Boolean? {
        if (!root.isVisibleToUser || root.childCount == 0) return null
        if (!rule.match.allowsPackage(root.packageName?.toString())) return false
        val selectors = gkdMatcher.snapshot(root)
        val match = findGkdMatchingNode(root, selectors, rule)
        if (match?.node != null) return true
        if (selectors.incomplete) return null
        if (match?.attempted == true) return false
        val snapshot = AutoSkipNodeSnapshot(root)
        if (findMatchingNode(snapshot, rule) != null) return true
        return false.takeUnless { snapshot.incomplete }
    }

    private fun findGkdMatchingNode(
        root: AccessibilityNodeInfo,
        snapshot: GkdSelectorSnapshot,
        rule: AutoSkipRule
    ): GkdSelectorMatch? {
        val match = rule.match
        val hasSelectorConditions = match.requiredGkdSelectors.isNotEmpty() || match.anyGkdSelectors.isNotEmpty()
        val officialOnly = hasSelectorConditions || match.hasPackageScope
        if (officialOnly) {
            val conditionsMatch = gkdMatcher.meetsConditions(
                snapshot, match.requiredGkdSelectors, match.anyGkdSelectors, match.excludeGkdSelectors
            )
            if (!conditionsMatch) {
                return GkdSelectorMatch(null, attempted = true)
            }
            if (match.gkdSelectors.isEmpty() && !hasSelectorConditions) return null
        } else {
            if (match.gkdSelectors.isEmpty() && match.excludeGkdSelectors.isEmpty()) return null
            if (gkdMatcher.hasAny(snapshot, match.excludeGkdSelectors)) return GkdSelectorMatch(null, attempted = true)
        }

        val result = gkdMatcher.findFirst(snapshot, match.gkdSelectors, match.visible, match.region, allowLegacy = !officialOnly)
        if (!rule.isBuiltinSkip || root.packageName?.toString() != XIAOMI_MARKET) return result
        if (result.node != null) {
            // Market also uses the exact word "跳过" for setup and update choices.
            val id = result.node.viewIdResourceName?.substringAfterLast('/')
            return if (id in MARKET_SETUP_IDS) GkdSelectorMatch(null, attempted = true) else result
        }
        if (officialOnly) return result

        // MiMo draws the label inside a custom view. Other "skip" ids can belong to install/setup screens.
        val countdown = gkdMatcher.findFirst(snapshot, MARKET_SPLASH_SELECTORS, visible = true, region = null)
        val node = countdown.node ?: return result
        val bounds = node.boundsInScreen()
        val text = node.text?.toString()?.trim().orEmpty()
        val description = node.contentDescription?.toString()?.trim().orEmpty()
        return if (node.packageName?.toString() == XIAOMI_MARKET && node.isEnabled && node.isClickable &&
            (text.isEmpty() || MARKET_COUNTDOWN.matches(text)) &&
            (description.isEmpty() || MARKET_COUNTDOWN.matches(description)) &&
            node.windowId == root.windowId && bounds.width() <= screenWidth * 0.4f &&
            bounds.height() <= screenHeight * 0.15f
        ) countdown else result
    }

    private fun findMatchingNode(snapshot: AutoSkipNodeSnapshot, rule: AutoSkipRule): AutoSkipNodeRef? {
        val generic = rule.source == AutoSkipRuleSource.BUILTIN &&
            rule.id in setOf("builtin.later.generic", "builtin.close.top_right")
        if (generic && !snapshot.hasAdLabel) return null
        return snapshot.nodes.firstOrNull { ref ->
            matches(ref, rule) && (!generic || isGenericDismissTarget(
                ref.text, ref.desc, rule.match, ref.clickable || ref.parent?.clickable == true
            ))
        }
    }

    private fun matches(ref: AutoSkipNodeRef, rule: AutoSkipRule): Boolean {
        val bounds = ref.bounds
        if (rule.match.visible && !ref.visibleToUser) return false
        if (!bounds.isReasonableForScreen(screenWidth, screenHeight)) return false
        if (rule.match.region?.contains(bounds, screenWidth, screenHeight) == false) return false
        if (matchesExcludedField(ref, rule.match)) return false
        return matchesPositiveField(ref, rule.match)
    }

    private fun matchesExcludedField(ref: AutoSkipNodeRef, match: AutoSkipMatch): Boolean {
        if (match.normalizedExcludeText.isNotEmpty() && matchesAny(ref.text, match.normalizedExcludeText)) return true
        if (match.normalizedExcludeDesc.isNotEmpty() && matchesAny(ref.desc, match.normalizedExcludeDesc)) return true
        if (match.normalizedExcludeResourceId.isNotEmpty() && matchesAny(ref.resourceId, match.normalizedExcludeResourceId)) return true
        return false
    }

    private fun matchesPositiveField(ref: AutoSkipNodeRef, match: AutoSkipMatch): Boolean {
        if (match.normalizedText.isNotEmpty() && matchesAny(ref.text, match.normalizedText)) return true
        if (match.normalizedDesc.isNotEmpty() && matchesAny(ref.desc, match.normalizedDesc)) return true
        if (match.normalizedResourceId.isNotEmpty() && matchesAny(ref.resourceId, match.normalizedResourceId)) return true
        if (match.normalizedClassName.isNotEmpty() && matchesAny(ref.className, match.normalizedClassName)) return true
        return false
    }

    private fun matchesAny(value: String?, patterns: List<String>): Boolean {
        if (patterns.isEmpty()) return true
        val target = value?.trim().orEmpty()
        if (target.isEmpty()) return false
        return patterns.any { pattern ->
            target.equals(pattern, ignoreCase = true) || target.contains(pattern, ignoreCase = true)
        }
    }

    private inner class AutoSkipNodeSnapshot(root: AccessibilityNodeInfo) {
        var incomplete = false
            private set
        val nodes = ArrayList<AutoSkipNodeRef>()
        val hasAdLabel by lazy(LazyThreadSafetyMode.NONE) {
            nodes.any { it.visibleToUser && (isAdLabel(it.text) || isAdLabel(it.desc)) }
        }

        init {
            append(root, parent = null)
        }

        private fun append(node: AccessibilityNodeInfo, parent: AutoSkipNodeRef?): AutoSkipNodeRef {
            val ref = AutoSkipNodeRef(
                node = node,
                parent = parent,
                bounds = node.boundsInScreen(),
                text = node.text?.toString(),
                desc = node.contentDescription?.toString(),
                resourceId = node.viewIdResourceName,
                className = node.className?.toString(),
                visibleToUser = node.isVisibleToUser,
                clickable = node.isClickable
            )
            nodes.add(ref)
            for (childIndex in 0 until node.childCount) {
                if (nodes.size >= MAX_NODE_SNAPSHOT_NODES) {
                    incomplete = true
                    break
                }
                val child = node.getChild(childIndex)
                if (child == null) {
                    incomplete = true
                    continue
                }
                append(child, ref)
            }
            return ref
        }
    }

    private companion object {
        private const val MAX_NODE_SNAPSHOT_NODES = 2_048
    }

    private class AutoSkipNodeRef(
        val node: AccessibilityNodeInfo,
        override val parent: AutoSkipNodeRef?,
        val bounds: Rect,
        val text: String?,
        val desc: String?,
        val resourceId: String?,
        val className: String?,
        val visibleToUser: Boolean,
        override val clickable: Boolean
    ) : AutoSkipTapNode {
        override val tapBounds = bounds.toTapBounds()
    }
}

private val MARKET_SETUP_IDS = setOf("provision_install_or_skip", "provision_skip", "query_skip", "skip_query", "btn_ota_recommend_skip")
private val MARKET_COUNTDOWN = Regex("""[0-9０-９]{1,2}\s*[sS秒]?""")
private const val MARKET_SPLASH_ID = "com.xiaomi.market:id/mimo_splash_skip_count_down"
private val MARKET_SPLASH_SELECTORS = listOf("""*[id="$MARKET_SPLASH_ID"]""")

/** Avoid a full tree walk on ordinary pages when a launch timer fires without a content event. */
internal fun hasLaunchCandidate(window: AutoSkipWindow, root: AccessibilityNodeInfo): Boolean =
    window.isLaunchPage ||
        (window.packageName == XIAOMI_MARKET && root.findAccessibilityNodeInfosByViewId(MARKET_SPLASH_ID).isNotEmpty()) ||
        root.findAccessibilityNodeInfosByText("跳").isNotEmpty() ||
        root.findAccessibilityNodeInfosByText("skip").isNotEmpty()

private val adLabels = setOf("广告", "廣告", "跳过广告", "跳過廣告", "ad", "ads", "advertisement", "skip ad", "sponsored")

internal fun isAdLabel(label: String?): Boolean = label?.trim()?.lowercase() in adLabels

internal fun isGenericDismissTarget(
    text: String?, desc: String?, match: AutoSkipMatch, clickable: Boolean
): Boolean {
    if (!clickable) return false
    // A label such as "关闭账号" must never match the generic "关闭" action.
    val label = text?.trim()?.takeIf { it.isNotEmpty() }
    if (label != null) return match.normalizedText.any { it.equals(label, ignoreCase = true) }
    return match.normalizedDesc.any { it.equals(desc?.trim(), ignoreCase = true) }
}

internal interface AutoSkipTapNode {
    val parent: AutoSkipTapNode?
    val tapBounds: AutoSkipTapBounds
    val clickable: Boolean
}

internal data class AutoSkipTapBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    fun isReasonableForScreen(screenWidth: Int, screenHeight: Int): Boolean {
        return isReasonableBounds(left, top, right, bottom, screenWidth, screenHeight)
    }

    fun pointAt(xRatio: Float, yRatio: Float): AutoSkipTapPoint {
        return AutoSkipTapPoint(
            (left + (right - left) * xRatio.coerceIn(0f, 1f)).toInt(),
            (top + (bottom - top) * yRatio.coerceIn(0f, 1f)).toInt()
        )
    }
}

internal data class AutoSkipTapPoint(val x: Int, val y: Int)

internal enum class AutoSkipTapMode {
    CENTER,
    TOP_RIGHT,
    BOTTOM_RIGHT,
    CUSTOM_RATIO,
    PROBE
}

internal data class AutoSkipTapRequest(
    val mode: AutoSkipTapMode,
    val customXRatio: Float = 0.5f,
    val customYRatio: Float = 0.5f
)

internal class AutoSkipTapPointResolver(
    private val screenWidth: Int,
    private val screenHeight: Int
) {
    fun resolve(node: AutoSkipTapNode, request: AutoSkipTapRequest): List<AutoSkipTapPoint> {
        val bounds = clickableBounds(node)
        if (!bounds.isReasonableForScreen(screenWidth, screenHeight)) return emptyList()
        return when (request.mode) {
            AutoSkipTapMode.CENTER -> listOf(bounds.pointAt(0.5f, 0.5f))
            AutoSkipTapMode.TOP_RIGHT -> listOf(bounds.pointAt(0.86f, 0.28f))
            AutoSkipTapMode.BOTTOM_RIGHT -> listOf(bounds.pointAt(0.86f, 0.72f))
            AutoSkipTapMode.CUSTOM_RATIO -> listOf(bounds.pointAt(request.customXRatio, request.customYRatio))
            AutoSkipTapMode.PROBE -> probePoints(node)
        }.filter { point -> point.x in 0 until screenWidth && point.y in 0 until screenHeight }
            .distinctBy { it.x to it.y }
    }

    private fun probePoints(node: AutoSkipTapNode): List<AutoSkipTapPoint> {
        val points = ArrayList<AutoSkipTapPoint>()
        val own = node.tapBounds
        if (own.isReasonableForScreen(screenWidth, screenHeight)) {
            points.add(own.pointAt(0.5f, 0.5f))
            points.add(own.pointAt(0.86f, 0.32f))
            points.add(own.pointAt(0.86f, 0.68f))
        }
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 3) {
            val bounds = parent.tapBounds
            if (bounds.isReasonableForScreen(screenWidth, screenHeight)) {
                points.add(bounds.pointAt(0.5f, 0.5f))
                points.add(bounds.pointAt(0.86f, 0.32f))
            }
            if (parent.clickable) break
            parent = parent.parent
            depth += 1
        }
        return points
    }

    private fun clickableBounds(node: AutoSkipTapNode): AutoSkipTapBounds {
        var candidate: AutoSkipTapNode? = node
        var depth = 0
        while (candidate != null && depth < 3) {
            val bounds = candidate.tapBounds
            if (candidate.clickable && bounds.isReasonableForScreen(screenWidth, screenHeight)) return bounds
            candidate = candidate.parent
            depth += 1
        }
        return node.tapBounds
    }
}

private class AccessibilityTapNode(
    private val node: AccessibilityNodeInfo,
    private val targetOnly: Boolean = false
) : AutoSkipTapNode {
    override val parent: AutoSkipTapNode?
        get() = if (targetOnly) null else node.parent?.let { AccessibilityTapNode(it) }
    override val tapBounds: AutoSkipTapBounds
        get() = node.boundsInScreen().toTapBounds()
    override val clickable: Boolean
        get() = node.isClickable
}

private fun Rect.toTapBounds(): AutoSkipTapBounds {
    return AutoSkipTapBounds(left, top, right, bottom)
}

private fun AutoSkipAction.toTapRequest(): AutoSkipTapRequest {
    return AutoSkipTapRequest(
        mode = AutoSkipTapMode.valueOf(tapStrategy.name),
        customXRatio = customXRatio,
        customYRatio = customYRatio
    )
}

data class AutoSkipMatchResult(
    val rule: AutoSkipRule,
    val node: AccessibilityNodeInfo,
    val points: List<Point>
)
