package com.hujiayucc.hook.autoskip

import android.os.Build
import android.util.SparseArray
import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.selector.NodeAdapter
import li.gkd.selector.Selector

/** One evaluation only. All rules see the same child slots, including unavailable children. */
internal class GkdSelectorSnapshot(
    rootNode: AccessibilityNodeInfo,
    val legacy: GkdLegacySelectorSnapshot
) {
    private var missingNodes = false
    val incomplete: Boolean get() = missingNodes || legacy.incomplete

    private val root by lazy(LazyThreadSafetyMode.NONE) { NodeRef(rootNode) }
    private val seen by lazy(LazyThreadSafetyMode.NONE) { hashSetOf(rootNode) }

    fun firstMatch(selector: Selector, accept: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        selector.match(root, Adapter)?.node?.takeIf(accept)?.let { return it }
        if (selector.isMatchRoot) return null
        // querySelectorAll materializes the entire result. Check each returned @target as we go.
        for (candidate in Adapter.getDescendants(root)) {
            val target = selector.match(candidate, Adapter)?.node ?: continue
            if (accept(target)) return target
        }
        return null
    }

    private inner class NodeRef(
        val node: AccessibilityNodeInfo,
        val parent: NodeRef? = null,
        val index: Int = 0
    ) {
        val depth: Int = if (parent == null) 0 else parent.depth + 1
        val childLimit = node.childCount.let { count ->
            if (count > MAX_CHILD_SIZE) missingNodes = true
            count.coerceAtMost(MAX_CHILD_SIZE)
        }
        val bounds by lazy(LazyThreadSafetyMode.NONE) { node.boundsInScreen() }
        private var children: SparseArray<NodeRef?>? = null

        fun child(index: Int): NodeRef? {
            if (index !in 0 until childLimit) return null
            val cache = children ?: SparseArray<NodeRef?>(minOf(childLimit, 8)).also { children = it }
            val slot = cache.indexOfKey(index)
            if (slot >= 0) return cache.valueAt(slot)
            // Accessibility providers can return the same logical node through multiple paths.
            if (seen.size > MAX_DESCENDANTS_SIZE) { // seen includes the root
                missingNodes = true
                return null
            }
            val child = node.getChild(index)?.takeIf { seen.add(it) }?.let { NodeRef(it, this, index) }
            if (child == null) missingNodes = true
            cache.put(index, child)
            return child
        }
    }

    private object Adapter : NodeAdapter<NodeRef>() {
        override fun getNodeKey(node: NodeRef): Any = node.node
        override fun getName(node: NodeRef): String? = node.node.className?.toString()
        override fun getParent(node: NodeRef): NodeRef? = node.parent
        override fun getChildCount(node: NodeRef): Int = node.childLimit
        override fun getChild(node: NodeRef, index: Int): NodeRef? = node.child(index)

        // Walk in pre-order without fetching later siblings or recursing on deep hierarchies.
        override fun getDescendants(node: NodeRef): Sequence<NodeRef> = sequence {
            var parent = node
            var index = 0
            while (true) {
                if (index < parent.childLimit) {
                    val child = parent.child(index++) ?: continue
                    yield(child)
                    parent = child
                    index = 0
                } else {
                    if (parent === node) break
                    index = parent.index + 1
                    parent = parent.parent ?: break
                }
            }
        }

        override fun getInvoke(target: Any, name: String, args: List<Any>): Any? {
            if (target !is NodeRef || name != "getChild") return null
            return target.child(args.singleOrNull() as? Int ?: return null)
        }

        override fun getAttr(target: Any, name: String): Any? {
            if (target !is NodeRef) return null
            val node = target.node
            return when (name) {
                "id" -> node.viewIdResourceName
                "vid" -> node.vid()
                "name", "className" -> node.className
                "text" -> node.text
                "desc", "description", "contentDescription" -> node.contentDescription
                "clickable" -> node.isClickable
                "focusable" -> node.isFocusable
                "checkable" -> node.isCheckable
                "checked" -> node.gkdCheckedOrNull()
                "editable" -> node.isEditable
                "longClickable" -> node.isLongClickable
                "visibleToUser" -> node.isVisibleToUser
                "left" -> target.bounds.left
                "top" -> target.bounds.top
                "right" -> target.bounds.right
                "bottom" -> target.bounds.bottom
                "width" -> target.bounds.width()
                "height" -> target.bounds.height()
                "childCount" -> node.childCount
                "index" -> target.index
                "depth" -> target.depth
                "parent" -> target.parent
                else -> null
            }
        }

        private fun AccessibilityNodeInfo.vid(): String? {
            val id = viewIdResourceName ?: return null
            val appId = packageName ?: return null
            if (!id.startsWith(appId) || !id.startsWith(":id/", appId.length)) return null
            return id.substring(appId.length + ":id/".length)
        }
    }

    private companion object {
        const val MAX_CHILD_SIZE = 512
        const val MAX_DESCENDANTS_SIZE = 4096
    }
}

internal fun AccessibilityNodeInfo.gkdCheckedOrNull(): Boolean? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        return when (checked) {
            AccessibilityNodeInfo.CHECKED_STATE_TRUE -> true
            AccessibilityNodeInfo.CHECKED_STATE_FALSE -> false
            else -> null
        }
    }
    @Suppress("DEPRECATION")
    return isChecked
}
