package com.hujiayucc.hook.hooker.app

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import java.util.Collections
import java.util.WeakHashMap

internal object CoolMarketViews {
    private const val COLLECTION_SELECT_ACTIVITY =
        "com.coolapk.market.view.collectionList.CollectionSelectActivity"

    fun scheduleReplyCloseIfMatch(view: View) {
        if (!isFeedDetailView(view)) return
        val adCard = findReplyNativeAdCard(view) ?: return
        collapseFeedItem(adCard)
    }

    private fun findOwningActivity(view: View): Activity? {
        var current: View? = view
        repeat(16) {
            var context: android.content.Context? = current?.context
            while (context != null) {
                if (context is Activity) return context
                val wrapper = context as? android.content.ContextWrapper ?: break
                val base = wrapper.baseContext
                if (base === context) break
                context = base
            }
            current = current?.parent as? View
        }
        return null
    }

    fun isCollectionSelectView(view: View): Boolean {
        return findOwningActivity(view)?.javaClass?.name == COLLECTION_SELECT_ACTIVITY
    }

    fun isFeedDetailView(view: View): Boolean {
        return findOwningActivity(view)?.javaClass?.name?.contains("FeedDetailActivity") == true
    }

    fun scanReplyCloseViews(root: View) {
        var visited = 0
        fun visit(node: View) {
            if (visited++ >= 2_000) return
            if (viewResourceName(node) == "close_view") {
                findReplyNativeAdCard(node)?.let { adCard ->
                    collapseFeedItem(adCard)
                }
            }
            (node as? ViewGroup)?.let { group ->
                for (index in 0 until group.childCount) {
                    if (visited >= 2_000) break
                    visit(group.getChildAt(index))
                }
            }
        }
        visit(root)
    }

    /**
     * 这个 close_view 的宿主动作会打开反馈面板；只把它作为广告卡结构的锚点。
     */
    private fun findReplyNativeAdCard(view: View): View? {
        if (viewResourceName(view) != "close_view") return null
        val className = view.javaClass.name
        if (className != "androidx.appcompat.widget.AppCompatImageView" &&
            className != "android.widget.ImageView"
        ) return null
        var current: View? = view
        repeat(12) {
            val node = current ?: return null
            if (viewResourceName(node) == "coolapk_card_view" && isReplyAdCard(node)) return node
            current = node.parent as? View
        }
        return null
    }

    /**
     * 评论区原生广告不进入 FeedReply，直接作为 coolapk_card_view 插入 GridView。
     * 资源链和广告子节点同时命中，避免把其它 close_view 当作广告关闭控件。
     */
    private fun isReplyAdCard(root: View): Boolean {
        var hasContentContainer = false
        var hasDescription = false
        var hasRelative = false
        var hasAdLabel = false
        var visited = 0

        fun visit(node: View) {
            if (visited++ >= 180) return
            when (viewResourceName(node)) {
                "content_container" -> hasContentContainer = true
                "description_view" -> hasDescription = true
                "relative_view" -> hasRelative = true
            }
            val text = (node as? android.widget.TextView)?.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            if (text == "广告" || text == "今日推荐" ||
                description.contains("NativeVideoAdView", ignoreCase = true)
            ) {
                hasAdLabel = true
            }
            if (hasContentContainer && hasDescription && hasRelative && hasAdLabel) return
            (node as? ViewGroup)?.let { group ->
                for (index in 0 until group.childCount) {
                    if (hasContentContainer && hasDescription && hasRelative && hasAdLabel) break
                    visit(group.getChildAt(index))
                }
            }
        }

        visit(root)
        return hasContentContainer && hasDescription && hasRelative && hasAdLabel
    }

    private fun viewResourceName(view: View): String {
        return runCatching {
            if (view.id == View.NO_ID || view.id == 0) ""
            else view.resources.getResourceEntryName(view.id)
        }.getOrDefault("")
    }

    fun readHolderItemView(value: Any?): View? {
        if (value == null) return null
        if (value is RecyclerView.ViewHolder) return value.itemView
        return runCatching {
            var type: Class<*>? = value.javaClass
            while (type != null) {
                val field = type.declaredFields.firstOrNull { it.name == "itemView" }
                if (field != null) {
                    field.isAccessible = true
                    return@runCatching field.get(value) as? View
                }
                type = type.superclass
            }
            null
        }.getOrNull()
    }

    fun resolveRecyclerItem(view: View?): View? {
        var current = view ?: return null
        repeat(16) {
            val parent = current.parent as? View ?: return current
            if (parent is RecyclerView) return current
            current = parent
        }
        return current
    }

    private data class FeedLayoutState(
        val height: Int,
        val width: Int,
        val minHeight: Int,
        val minWidth: Int,
        val leftMargin: Int,
        val topMargin: Int,
        val rightMargin: Int,
        val bottomMargin: Int
    )

    private val feedLayoutStates = Collections.synchronizedMap(WeakHashMap<View, FeedLayoutState>())

    fun collapseFeedItem(itemView: View) {
        runCatching {
            val params = itemView.layoutParams ?: return@runCatching
            val marginParams = params as? ViewGroup.MarginLayoutParams
            feedLayoutStates.putIfAbsent(
                itemView,
                FeedLayoutState(
                    height = params.height,
                    width = params.width,
                    minHeight = itemView.minimumHeight,
                    minWidth = itemView.minimumWidth,
                    leftMargin = marginParams?.leftMargin ?: 0,
                    topMargin = marginParams?.topMargin ?: 0,
                    rightMargin = marginParams?.rightMargin ?: 0,
                    bottomMargin = marginParams?.bottomMargin ?: 0
                )
            )
            params.height = 0
            itemView.minimumHeight = 0
            if (marginParams != null) {
                marginParams.topMargin = 0
                marginParams.bottomMargin = 0
            }
            itemView.visibility = View.GONE
            itemView.layoutParams = params
            itemView.requestLayout()
            (itemView.parent as? ViewGroup)?.requestLayout()
        }
    }

    fun restoreFeedItem(itemView: View) {
        runCatching {
            val params = itemView.layoutParams ?: return@runCatching
            val saved = feedLayoutStates.remove(itemView)
            if (saved != null) {
                params.height = saved.height
                params.width = saved.width
                itemView.minimumHeight = saved.minHeight
                itemView.minimumWidth = saved.minWidth
                (params as? ViewGroup.MarginLayoutParams)?.let { marginParams ->
                    marginParams.leftMargin = saved.leftMargin
                    marginParams.topMargin = saved.topMargin
                    marginParams.rightMargin = saved.rightMargin
                    marginParams.bottomMargin = saved.bottomMargin
                }
                itemView.layoutParams = params
                itemView.visibility = View.VISIBLE
                itemView.requestLayout()
                (itemView.parent as? ViewGroup)?.requestLayout()
            } else if (itemView.visibility != View.VISIBLE) {
                itemView.visibility = View.VISIBLE
            }
        }
    }

    fun isAdRelatedView(view: View): Boolean {
        val value = buildString {
            append(view.javaClass.name)
            append(' ')
            append(view.contentDescription?.toString().orEmpty())
            if (view is android.widget.TextView) append(' ').append(view.text?.toString().orEmpty())
            runCatching {
                if (view.id != View.NO_ID && view.id != 0) {
                    append(' ').append(view.resources.getResourceEntryName(view.id))
                }
            }
        }.lowercase()
        return value.contains("ad") || value.contains("splash") ||
            value.contains("skip") || value.contains("close") || value.contains("关闭") ||
            value.contains("跳过") || view.javaClass.name.startsWith("com.bytedance.sdk.openadsdk") ||
            view.javaClass.name.startsWith("com.kwad.") ||
            view.javaClass.name.startsWith("com.miui.zeus.mimo.") ||
            view.javaClass.name.startsWith("com.smartdigimkt.sdk")
    }

}
