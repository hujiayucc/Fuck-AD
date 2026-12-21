package com.hujiayucc.hook.autoskip

import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.selector.Selector
import li.gkd.selector.SelectorCompileResult

internal class GkdOfficialSelectorMatcher(
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val fallback: GkdSelectorMatcher
) {
    private val selectorCache = SelectorCache<Selector>()

    fun snapshot(root: AccessibilityNodeInfo): GkdSelectorSnapshot {
        return GkdSelectorSnapshot(root, fallback.snapshot(root))
    }

    fun findFirst(
        root: AccessibilityNodeInfo,
        selectors: List<String>,
        visible: Boolean,
        region: AutoSkipRegion?
    ): GkdSelectorMatch = findFirst(snapshot(root), selectors, visible, region)

    @JvmOverloads
    fun findFirst(
        snapshot: GkdSelectorSnapshot,
        selectors: List<String>,
        visible: Boolean,
        region: AutoSkipRegion?,
        allowLegacy: Boolean = true
    ): GkdSelectorMatch {
        var attempted = !allowLegacy
        for (raw in selectors) {
            val source = raw.trim()
            if (source.isEmpty()) continue
            val match = queryOfficial(source) { selector ->
                attempted = true
                val node = snapshot.firstMatch(selector) { isUsable(it, visible, region) }
                GkdSelectorMatch(node, attempted = true)
            } ?: if (allowLegacy) fallback.findFirst(snapshot.legacy, listOf(source), visible, region) else continue
            if (match.node != null) return match
            attempted = attempted || match.attempted
        }
        return GkdSelectorMatch(null, attempted)
    }

    fun hasAny(root: AccessibilityNodeInfo, selectors: List<String>): Boolean {
        return hasAny(snapshot(root), selectors)
    }

    fun hasAny(snapshot: GkdSelectorSnapshot, selectors: List<String>): Boolean {
        return selectors.any { raw ->
            val source = raw.trim()
            if (source.isEmpty()) return@any false
            queryOfficial(source) { snapshot.firstMatch(it) { true } != null }
                ?: fallback.hasAny(snapshot.legacy, listOf(source))
        }
    }

    fun meetsConditions(
        snapshot: GkdSelectorSnapshot,
        required: List<String>,
        any: List<String>,
        excluded: List<String>
    ): Boolean {
        if (!required.all { hasOfficialMatch(snapshot, it) == true }) return false
        if (any.isNotEmpty() && any.none { hasOfficialMatch(snapshot, it) == true }) return false
        if (excluded.isEmpty()) return true
        return excluded.all { hasOfficialMatch(snapshot, it) == false } && !snapshot.incomplete
    }

    private fun hasOfficialMatch(snapshot: GkdSelectorSnapshot, source: String): Boolean? {
        val selector = source.trim()
        if (selector.isEmpty()) return null
        return queryOfficial(selector) { snapshot.firstMatch(it) { true } != null }
    }

    // A valid selector that missed must not be retried under looser legacy semantics.
    private inline fun <T : Any> queryOfficial(source: String, query: (Selector) -> T): T? {
        return try {
            val selector = selectorCache.getOrPut(source) {
                (Selector.compile(source) as? SelectorCompileResult.Success)?.value
            } ?: return null
            query(selector)
        } catch (_: Exception) {
            null
        }
    }

    private fun isUsable(node: AccessibilityNodeInfo, visible: Boolean, region: AutoSkipRegion?): Boolean {
        if (visible && !node.isVisibleToUser) return false
        val bounds = node.boundsInScreen()
        if (!bounds.isReasonableForScreen(screenWidth, screenHeight)) return false
        return region?.contains(bounds, screenWidth, screenHeight) != false
    }
}
