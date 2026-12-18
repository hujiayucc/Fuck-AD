package com.hujiayucc.hook.autoskip

/** One dispatched tap. Only the first observation on the original token may request another tap. */
internal class AutoSkipPostClickCheck(private val original: AutoSkipWindow) {
    private var observations = 0
    private var absentOn: AutoSkipWindow? = null

    /** Null requests another read. An unreadable tree is never evidence of disappearance. */
    fun sample(
        current: AutoSkipWindow?,
        mayInspect: (AutoSkipWindow) -> Boolean,
        targetVisible: (AutoSkipWindow) -> Boolean?
    ): AutoSkipClickVerification? {
        observations++
        val previous = absentOn
        absentOn = null
        if (current != null && (current.packageName != original.packageName || current.appVisit != original.appVisit)) {
            return changed()
        }
        if (original.splashDismissedToHome) {
            return if (mayInspect(original)) disappeared() else unverified()
        }
        if (current == null) return waitForPage()
        if (!mayInspect(current)) return if (current.samePageAs(original)) unverified() else changed()

        val originalRead = observations == 1 && current === original
        return when (targetVisible(current)) {
            true -> {
                // A close button on another page might be a completely different target.
                if (!current.samePageAs(original)) return unverified()
                AutoSkipClickVerification(!originalRead, "ok; verified: target still visible")
            }
            false -> {
                // Structural events renew the action token even when the page is unchanged.
                if (originalRead || current.samePageAs(previous)) {
                    disappeared()
                } else {
                    absentOn = current
                    // A layout refresh during traversal can discard an otherwise complete
                    // scan. If the first usable absence is on the last slot, give it one
                    // more read on the original page. Never extend a run of unknown reads.
                    if (observations == MAX_OBSERVATIONS && current.samePageAs(original)) null else waitForPage()
                }
            }
            null -> waitForPage()
        }
    }

    private fun waitForPage() = if (observations < MAX_OBSERVATIONS) null else unverified()

    private fun changed() = AutoSkipClickVerification(true, "ok; verified: window changed")

    private fun disappeared() = AutoSkipClickVerification(true, "ok; verified: target disappeared")

    private fun AutoSkipWindow.samePageAs(other: AutoSkipWindow?) =
        other != null && id == other.id && activity == other.activity

    private fun unverified() = AutoSkipClickVerification(true, "ok; verification unavailable: no stable window")

    private companion object {
        const val MAX_OBSERVATIONS = 3
    }
}
