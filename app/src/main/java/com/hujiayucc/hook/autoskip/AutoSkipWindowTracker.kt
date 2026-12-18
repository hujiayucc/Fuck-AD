package com.hujiayucc.hook.autoskip

/**
 * Each state transition creates a distinct token, even when Android reuses an id
 * and activity on the way back. Only the event thread publishes page identities.
 */
internal class AutoSkipWindow(
    val packageName: String,
    val id: Int,
    val activity: String,
    val appVisit: Long = 0L,
    val verificationOnly: Boolean = false
) {
    // Only the event thread can attest to a transition that finished between verification reads.
    @Volatile
    var splashDismissedToHome = false
}

/** This verified splash is a separate window. Other dialogs must still cancel every action. */
internal fun isKaraokeSplash(packageName: String, activity: String?): Boolean =
    packageName == "com.tencent.karaoke" && activity == "com.tencent.karaoke.module.splash.ui.SplashAdDialog"

internal class AutoSkipWindowTracker {
    // A round trip through another app can happen entirely between two verification reads.
    private var lastPagePackage: String? = null
    private var appVisit = 0L
    private var pageEventTime = 0L
    private var closingSplash: ClosingSplash? = null

    private class ClosingSplash(val dialog: AutoSkipWindow, val nextId: Int)

    @Volatile
    var observed: AutoSkipWindow? = null
        private set

    // A non-active overlay may interrupt verification. It must never authorize another tap.
    val current: AutoSkipWindow? get() = observed?.takeUnless { it.verificationOnly }

    fun observe(
        packageName: String,
        windowId: Int,
        className: String,
        stateChanged: Boolean,
        windowsChanged: Boolean,
        activePackage: String = "",
        activeWindowId: Int = -1,
        eventTime: Long = 0L,
        windowRemoved: Boolean = false
    ): AutoSkipWindow? {
        val previous = observed
        val frame = stateChanged && windowId >= 0 && className == "android.widget.FrameLayout"
        val backgroundFrame = frame && activeWindowId >= 0 && activeWindowId != windowId &&
            packageName.isNotBlank() && packageName != activePackage
        // The home activity can be covered by a login dialog before the first verification.
        // Only attest removal of this exact splash token followed by its active home window.
        if (windowsChanged && windowRemoved && eventTime >= pageEventTime && previous != null && previous.id == windowId &&
            isKaraokeSplash(previous.packageName, previous.activity) && activePackage == previous.packageName &&
            activeWindowId >= 0 && activeWindowId != windowId
        ) {
            closingSplash = ClosingSplash(previous, activeWindowId)
            observed = null
            return null
        }
        val closing = closingSplash
        if (stateChanged && closing != null) {
            if (backgroundFrame && activeWindowId == closing.nextId && activePackage == closing.dialog.packageName) {
                return null
            }
            closingSplash = null
            if (eventTime >= pageEventTime && packageName == closing.dialog.packageName && activePackage == packageName &&
                windowId == closing.nextId && activeWindowId == windowId &&
                className == "com.tencent.karaoke.module.main.ui.MainTabActivity"
            ) closing.dialog.splashDismissedToHome = true
        }
        // Another window can emit content updates while the launch page stays in front.
        // Only retain its page identity if the service independently observed the exact active root.
        val activeConfirmed = previous != null && previous.packageName == activePackage && previous.id == activeWindowId
        val backgroundContent = !stateChanged && !windowsChanged && activeConfirmed &&
            activeWindowId != windowId && packageName != activePackage
        // MIUI delivers some starting windows (even the previous app's) out of order.
        // Compare event creation times, not delivery order or window ids. Never reuse a click.
        val lateStartingWindow = frame && activeConfirmed && eventTime > 0L && eventTime < pageEventTime
        val refresh = windowsChanged || backgroundContent || lateStartingWindow
        observed = when {
            // Background updates can arrive throughout a long tree read. With no tap
            // left to invalidate, keep that read only while the exact foreground is attested.
            backgroundContent && previous?.verificationOnly == true && windowId >= 0 && packageName.isNotBlank() ->
                previous
            refresh -> previous?.let { AutoSkipWindow(it.packageName, it.id, it.activity, it.appVisit, it.verificationOnly) }
            // Some apps draw the opening ad directly on their home activity. A foreign
            // frame cannot authorize another tap, even when the same root is still active.
            backgroundFrame && activeConfirmed && previous != null ->
                AutoSkipWindow(previous.packageName, previous.id, previous.activity, previous.appVisit, verificationOnly = true)
            stateChanged -> if (windowId >= 0 && packageName.isNotBlank() &&
                (isPage(className) || isKaraokeSplash(packageName, className))
            ) {
                pageEventTime = eventTime
                if (packageName != lastPagePackage) {
                    lastPagePackage = packageName
                    appVisit++
                }
                AutoSkipWindow(packageName, windowId, className, appVisit)
            } else null
            previous?.packageName == packageName && previous.id == windowId -> previous
            else -> null
        }
        return if (refresh) null else current
    }

    fun matches(window: AutoSkipWindow, packageName: CharSequence?, windowId: Int): Boolean =
        !window.verificationOnly && matchesForVerification(window, packageName, windowId)

    fun matchesForVerification(window: AutoSkipWindow, packageName: CharSequence?, windowId: Int): Boolean =
        observed === window && window.packageName == packageName?.toString() && window.id == windowId

    private fun isPage(name: String): Boolean {
        if (name.isBlank() || name.startsWith("android.") || name.startsWith("androidx.")) return false
        val simple = name.substringAfterLast('.')
        return listOf("dialog", "popup", "widget", "view", "layout", "button", "toast")
            .none { simple.endsWith(it, ignoreCase = true) }
    }
}
