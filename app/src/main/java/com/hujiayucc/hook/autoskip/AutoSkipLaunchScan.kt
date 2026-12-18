package com.hujiayucc.hook.autoskip

internal const val XIAOMI_MARKET = "com.xiaomi.market"

internal val AutoSkipWindow.isLaunchPage: Boolean
    get() = activity.contains("Splash", ignoreCase = true) ||
        (packageName == XIAOMI_MARKET && activity.endsWith(".MarketTabActivity"))

/** A separately announced splash dialog gets its own first layout read, once per foreground visit. */
internal class AutoSkipLaunchTrigger {
    private var lastVisit = -1L
    private var lastSplashVisit = -1L
    private var lastDialogVisit = -1L

    fun shouldStart(page: AutoSkipWindow): Boolean {
        val visit = page.appVisit
        val firstPage = lastVisit != visit
        val firstSplash = lastSplashVisit != visit && page.isLaunchPage
        val firstDialog = lastDialogVisit != visit && isKaraokeSplash(page.packageName, page.activity)
        lastVisit = visit
        if (firstSplash) lastSplashVisit = visit
        if (firstDialog) lastDialogVisit = visit
        return firstPage || firstSplash || firstDialog
    }
}

/** A finite set of fresh lookups for a foreground visit. No node or tap is retained. */
internal class AutoSkipLaunchScan(
    val firstPage: AutoSkipWindow,
    val revision: Long,
    private val startedAt: Long
) {
    // The first state event may precede the skip label by a few frames.
    private var nextIndex = if (firstPage.isLaunchPage) 0 else 1

    // Skip missed slots if the worker was busy. Never catch up with a burst of scans.
    fun nextDelay(now: Long): Long? {
        val elapsed = now - startedAt
        if (elapsed < 0) return null
        while (nextIndex < OFFSETS_MS.size) {
            val delay = OFFSETS_MS[nextIndex++] - elapsed
            if (delay > 0) return delay
        }
        return null
    }

    fun isCurrent(page: AutoSkipWindow?, currentRevision: Long, now: Long): Boolean =
        revision == currentRevision && now - startedAt in 0L..MAX_AGE_MS &&
            (page == null || (page.appVisit == firstPage.appVisit && page.packageName == firstPage.packageName))

    private companion object {
        val OFFSETS_MS = longArrayOf(50L, 200L, 600L, 1_250L, 2_200L, 3_300L)
        const val MAX_AGE_MS = 3_600L
    }
}

internal const val BUILTIN_SKIP_ID = "builtin.skip.top_right"

internal val AutoSkipRule.isBuiltinSkip: Boolean
    get() = source == AutoSkipRuleSource.BUILTIN && id == BUILTIN_SKIP_ID

internal fun ruleCooldownKey(packageName: String, rule: AutoSkipRule) = "$packageName:${rule.id}"
