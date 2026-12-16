package com.hujiayucc.hook.autoskip

/**
 * Each state transition creates a distinct token, even when Android reuses an id
 * and activity on the way back. Only the event thread publishes page identities.
 */
internal class AutoSkipWindow(val packageName: String, val id: Int, val activity: String)

internal class AutoSkipWindowTracker {
    @Volatile
    var current: AutoSkipWindow? = null
        private set

    fun observe(
        packageName: String,
        windowId: Int,
        className: String,
        stateChanged: Boolean,
        windowsChanged: Boolean
    ): AutoSkipWindow? {
        val previous = current
        current = when {
            stateChanged -> if (windowId >= 0 && packageName.isNotBlank() && isPage(className)) {
                AutoSkipWindow(packageName, windowId, className)
            } else null
            // Structural events often carry no package. Invalidate any pending work,
            // then wait for content from the same window or a new page announcement.
            windowsChanged -> previous?.let { AutoSkipWindow(it.packageName, it.id, it.activity) }
            previous?.packageName == packageName && previous.id == windowId -> previous
            else -> null
        }
        return if (windowsChanged) null else current
    }

    fun matches(window: AutoSkipWindow, packageName: CharSequence?, windowId: Int): Boolean =
        current === window && window.packageName == packageName?.toString() && window.id == windowId

    private fun isPage(name: String): Boolean {
        if (name.isBlank() || name.startsWith("android.") || name.startsWith("androidx.")) return false
        val simple = name.substringAfterLast('.')
        return listOf("dialog", "popup", "widget", "view", "layout", "button", "toast")
            .none { simple.endsWith(it, ignoreCase = true) }
    }
}
