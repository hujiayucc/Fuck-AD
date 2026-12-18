package com.hujiayucc.hook.autoskip

import android.view.accessibility.AccessibilityNodeInfo

internal class GkdSelectorMatcher(
    private val screenWidth: Int,
    private val screenHeight: Int
) {
    private val expressionCache = SelectorCache<GkdSelectorExpression>()

    fun snapshot(root: AccessibilityNodeInfo): GkdLegacySelectorSnapshot {
        return GkdLegacySelectorSnapshotImpl(root)
    }

    fun findFirst(
        root: AccessibilityNodeInfo,
        selectors: List<String>,
        visible: Boolean,
        region: AutoSkipRegion?
    ): GkdSelectorMatch {
        return findFirst(snapshot(root), selectors, visible, region)
    }

    fun findFirst(
        snapshot: GkdLegacySelectorSnapshot,
        selectors: List<String>,
        visible: Boolean,
        region: AutoSkipRegion?
    ): GkdSelectorMatch {
        if (selectors.isEmpty()) return GkdSelectorMatch(null, attempted = false)
        var attempted = false
        selectors.forEach { selector ->
            val expression = expression(selector) ?: return@forEach
            val nodeIndex = snapshot.nodeIndexOrNull() ?: return GkdSelectorMatch(null, attempted)
            attempted = true
            expression.match(nodeIndex).firstOrNull { ref ->
                isUsable(ref.node, visible, region)
            }?.let { return GkdSelectorMatch(it.node, attempted = true) }
        }
        return GkdSelectorMatch(null, attempted)
    }

    fun hasAny(root: AccessibilityNodeInfo, selectors: List<String>): Boolean {
        return hasAny(snapshot(root), selectors)
    }

    fun hasAny(snapshot: GkdLegacySelectorSnapshot, selectors: List<String>): Boolean {
        if (selectors.isEmpty()) return false
        return selectors.any { selector ->
            val expression = expression(selector) ?: return@any false
            val nodeIndex = snapshot.nodeIndexOrNull() ?: return false
            expression.match(nodeIndex).isNotEmpty()
        }
    }

    private fun expression(selector: String): GkdSelectorExpression? {
        val normalized = selector.trim()
        if (normalized.isBlank()) return null
        return expressionCache.getOrPut(normalized) {
            runCatching { GkdSelectorParser(normalized).parse() }.getOrNull()
        }
    }

    private fun isUsable(node: AccessibilityNodeInfo, visible: Boolean, region: AutoSkipRegion?): Boolean {
        val bounds = node.boundsInScreen()
        if (visible && !node.isVisibleToUser) return false
        if (!bounds.isReasonableForScreen(screenWidth, screenHeight)) return false
        if (region?.contains(bounds, screenWidth, screenHeight) == false) return false
        return true
    }
}

internal data class GkdSelectorMatch(
    val node: AccessibilityNodeInfo?,
    val attempted: Boolean
)

internal interface GkdLegacySelectorSnapshot {
    val incomplete: Boolean
}

private class GkdLegacySelectorSnapshotImpl(root: AccessibilityNodeInfo) : GkdLegacySelectorSnapshot {
    private val index = lazy { GkdNodeIndex(root) }
    val nodeIndex: GkdNodeIndex by index
    override val incomplete: Boolean get() = index.isInitialized() && nodeIndex.incomplete
}

private fun GkdLegacySelectorSnapshot.nodeIndexOrNull(): GkdNodeIndex? {
    return (this as? GkdLegacySelectorSnapshotImpl)?.nodeIndex
}

internal class GkdNodeIndex(root: AccessibilityNodeInfo) {
    var incomplete = false
        private set
    val nodes = ArrayList<GkdNodeRef>()

    init {
        append(root, null, 0, 0)
    }

    private fun append(node: AccessibilityNodeInfo, parent: GkdNodeRef?, index: Int, depth: Int): GkdNodeRef {
        val ref = GkdNodeRef(node, parent, index, depth, nodes.size)
        nodes.add(ref)
        for (childIndex in 0 until node.childCount) {
            if (nodes.size >= MAX_NODES) {
                incomplete = true
                break
            }
            val child = node.getChild(childIndex)
            if (child == null) {
                incomplete = true
                continue
            }
            ref.children.add(append(child, ref, childIndex, depth + 1))
        }
        return ref
    }

    companion object {
        private const val MAX_NODES = 1200
    }
}

internal class GkdNodeRef(
    val node: AccessibilityNodeInfo,
    val parent: GkdNodeRef?,
    val index: Int,
    val depth: Int,
    val order: Int
) {
    val children = ArrayList<GkdNodeRef>()
}
