package com.hujiayucc.hook.autoskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSkipPostClickCheckTest {
    private val tracker = AutoSkipWindowTracker()
    private val original = enter("app.SplashActivity", 1)
    private val check = AutoSkipPostClickCheck(original)
    private val originalResult = AutoSkipExecutionResult(true, "gesture", null, VERIFICATION_SCHEDULED_MESSAGE)
    private val karaoke = "com.tencent.karaoke"
    private val splash = "com.tencent.karaoke.module.splash.ui.SplashAdDialog"
    private val home = "com.tencent.karaoke.module.main.ui.MainTabActivity"
    private val login = "com.tencent.karaoke.common.logindelay.ui.LoginDelayInterruptDialog"

    @Test
    fun splashRemovedThenHomeBrieflyVisibleBeforeLoginConfirmsWithoutReadingLogin() {
        val dialog = enter(splash, 58, karaoke)
        val receipt = AutoSkipPostClickCheck(dialog)
        assertNull(tracker.observe("", 58, "", false, true, karaoke, 59, windowRemoved = true))
        assertNull(tracker.current)
        tracker.observe(karaoke, 59, "android.widget.FrameLayout", false, false, karaoke, 59)
        tracker.observe("other", 53, "android.widget.FrameLayout", true, false, karaoke, 59)
        assertNull(tracker.current)
        tracker.observe(karaoke, 59, home, true, false, karaoke, 59)
        tracker.observe(karaoke, 60, login, true, false, karaoke, 60)
        assertNull(tracker.current)
        val status = receipt.sample(tracker.current, { it === dialog }) { error("No login inspection") }
        assertRecordedWithoutRetry(status, "confirmed")
        val disabled = AutoSkipPostClickCheck(dialog).sample(null, { false }) { error("Disabled") }
        assertRecordedWithoutRetry(disabled, "unverified")
        val switched = AutoSkipPostClickCheck(dialog).sample(enter("other.Home", 61, "other"), { true }) {
            error("An app transition must not trigger inspection")
        }
        assertRecordedWithoutRetry(switched, "changed")
    }

    @Test
    fun aBackgroundFrameCanPreserveTwoReadOnlyChecksButNeverAnAction() {
        val pkg = "com.tencent.qqlive"
        val page = enter("com.tencent.qqlive.ona.activity.SplashHomeActivity", 98, pkg)
        val receipt = AutoSkipPostClickCheck(page)
        assertNull(tracker.observe("other", 53, "android.widget.FrameLayout", true, false, pkg, 98, 1820L))
        val readOnly = requireNotNull(tracker.observed)
        assertNull(tracker.current)
        assertFalse(tracker.matches(page, pkg, 98))
        assertFalse(tracker.matches(readOnly, pkg, 98))
        assertTrue(tracker.matchesForVerification(readOnly, pkg, 98))
        assertFalse(tracker.matchesForVerification(readOnly, "other", 98))
        assertFalse(tracker.matchesForVerification(readOnly, pkg, 53))
        assertNull(receipt.sample(readOnly, { true }) { false })
        tracker.observe("", 53, "", false, true)
        assertNull(tracker.observe(pkg, 98, "android.widget.FrameLayout", false, false, pkg, 98))
        assertNull(tracker.current)
        assertRecordedWithoutRetry(receipt.sample(tracker.observed, { true }) { false }, "confirmed")
        tracker.observe(pkg, 99, "android.app.Dialog", true, false, pkg, 99)
        assertNull(tracker.observed)
    }

    @Test
    fun huyaAdOnHomeKeepsOnlyTheIndependentlyConfirmedForegroundForVerification() {
        val pkg = "com.duowan.kiwi"
        val page = enter("com.duowan.kiwi.homepage.Homepage", 39224, pkg)
        val receipt = AutoSkipPostClickCheck(page)
        assertFalse(page.isLaunchPage)
        assertNull(tracker.observe("other", 8853, "android.widget.FrameLayout", true, false, pkg, page.id))
        val readOnly = requireNotNull(tracker.observed)
        assertNull(tracker.current)
        assertFalse(tracker.matches(page, pkg, page.id))
        assertFalse(tracker.matches(readOnly, pkg, page.id))
        assertTrue(tracker.matchesForVerification(readOnly, pkg, page.id))
        assertNull(receipt.sample(readOnly, { true }) { false })
        tracker.observe("", 8853, "", false, true)
        assertNull(tracker.observe(pkg, page.id, "android.view.View", false, false, pkg, page.id))
        assertNull(tracker.current)
        assertRecordedWithoutRetry(receipt.sample(tracker.observed, { true }) { false }, "confirmed")
    }

    @Test
    fun foreignFrameCannotPreserveAnUnconfirmedHomeWindow() {
        for ((pkg, id) in listOf("" to -1, "other" to 42, "app" to 23, "app" to 19)) {
            enter("app.Homepage", 42)
            tracker.observe("other", 23, "android.widget.FrameLayout", true, false, pkg, id)
            assertNull(tracker.observed)
        }
        enter("app.Homepage", 42)
        tracker.observe("other", 23, "android.app.Dialog", true, false, "app", 42)
        assertNull(tracker.observed)
    }

    @Test
    fun videoLastCompleteReadCanBeCorroboratedAfterTwoInterruptedScans() {
        val pkg = "com.tencent.qqlive"
        val page = enter("com.tencent.qqlive.ona.activity.SplashHomeActivity", 39221, pkg)
        val receipt = AutoSkipPostClickCheck(page)
        tracker.observe("other", 8853, "android.widget.FrameLayout", true, false, pkg, page.id)
        assertNull(receipt.sample(tracker.observed, { true }) { null })
        assertNull(receipt.sample(tracker.observed, { true }) { token ->
            tracker.observe("", 8853, "", false, true)
            false.takeIf { tracker.matchesForVerification(token, pkg, page.id) }
        })
        assertNull(receipt.sample(tracker.observed, { true }) { false })
        tracker.observe("", 8853, "", false, true)
        assertRecordedWithoutRetry(receipt.sample(tracker.observed, { true }) { false }, "confirmed")
        assertNull(tracker.current)
    }

    @Test
    fun extraReadDoesNotRetryAndNeedsTheSamePageAndACompleteAbsence() {
        fun lastRead(expected: String, last: () -> AutoSkipWindow, visible: Boolean?) {
            val receipt = AutoSkipPostClickCheck(original)
            repeat(2) { assertNull(receipt.sample(original, { true }) { null }) }
            assertNull(receipt.sample(original, { true }) { false })
            assertRecordedWithoutRetry(receipt.sample(last(), { true }) { visible }, expected)
        }
        lastRead("failed", { original }, true)
        lastRead("unverified", { original }, null)
        lastRead("unverified", { enter("app.HomeActivity", 2) }, false)
        lastRead("changed", { enter("other.HomeActivity", 3, "other") }, false)
    }

    @Test
    fun overlayWrongWindowAndUnrelatedActivityCannotConfirmSplashDismissal() {
        fun unresolved(
            removedId: Int = 58,
            removed: Boolean = true,
            nextId: Int = 59,
            activeId: Int = 59,
            nextPage: String = home,
            activePackage: String = karaoke
        ) {
            val dialog = enter(splash, 58, karaoke)
            val receipt = AutoSkipPostClickCheck(dialog)
            tracker.observe("", removedId, "", false, true, activePackage, 59, windowRemoved = removed)
            tracker.observe(karaoke, nextId, nextPage, true, false, karaoke, activeId)
            tracker.observe(karaoke, 60, login, true, false, karaoke, 60)
            assertNull(receipt.sample(tracker.current, { true }) { error("No login inspection") })
        }
        unresolved(removed = false)
        unresolved(removedId = 57)
        unresolved(nextId = 63, activeId = 63)
        unresolved(activeId = 60)
        unresolved(nextPage = login)
        unresolved(activePackage = "other")
    }

    @Test
    fun missingTargetOnOriginalTokenConfirmsImmediately() {
        assertRecordedWithoutRetry(sample(original, false), "confirmed")
    }

    @Test
    fun visibleTargetOnFirstReadOfOriginalTokenAllowsRetry() {
        val verification = requireNotNull(sample(original, true))
        assertEquals("failed", verificationKind(verification.message))

        val retryResult = AutoSkipExecutionResult(true, "root", null, VERIFICATION_SCHEDULED_MESSAGE)
        val outcome = runAutoSkipVerificationFlow(originalResult, { verification }, { retryResult })
        assertEquals(AutoSkipVerificationOutcome(null, true), outcome)
    }

    @Test
    fun pendingVerificationSchedulesAnotherReadWithoutRecordingOrRetrying() {
        val outcome = runAutoSkipVerificationFlow(originalResult, { null }) {
            error("Pending verification must not retry")
        }

        assertEquals(AutoSkipVerificationOutcome(null, false, observeAgain = true), outcome)
    }

    @Test
    fun refreshedTokensForTheSamePageNeedTwoMissingTargetReads() {
        val firstRefresh = refresh()
        assertNotSame(original, firstRefresh)
        assertNull(sample(firstRefresh, false))

        val secondRefresh = refresh()
        assertNotSame(firstRefresh, secondRefresh)
        assertRecordedWithoutRetry(sample(secondRefresh, false), "confirmed")
    }

    @Test
    fun newHomePageCanConfirmAfterTheWindowWasUnavailable() {
        assertNull(check.sample(null, { true }) { error("Missing window must not be inspected") })

        val home = enter("app.HomeActivity", 2)
        assertNull(sample(home, false))
        assertRecordedWithoutRetry(sample(home, false), "confirmed")
    }

    @Test
    fun visibleTargetOnRefreshedPageCannotTriggerRetry() {
        assertRecordedWithoutRetry(sample(refresh(), true), "failed")
    }

    @Test
    fun visibleTargetAfterAnUnreadableOriginalWindowCannotTriggerRetry() {
        assertNull(sample(original, null))
        assertRecordedWithoutRetry(sample(original, true), "failed")
    }

    @Test
    fun similarButtonOnDifferentPageIsNotEvidenceOfFailure() {
        assertRecordedWithoutRetry(sample(enter("app.HomeActivity", 2), true), "unverified")
    }

    @Test
    fun returningFromAnotherAppBetweenReadsCannotConfirm() {
        assertNull(sample(refresh(), false))
        enter("other.HomeActivity", 2, "other")
        val returned = enter(original.activity, original.id)
        val verification = check.sample(returned, { true }) { error("Cannot reuse a previous app visit") }
        assertRecordedWithoutRetry(verification, "changed")
    }

    @Test
    fun suspendedVerificationOnOriginalPageIsNotAWindowChange() {
        val verification = check.sample(original, { false }) { error("Inspection was disabled") }
        assertRecordedWithoutRetry(verification, "unverified")
    }

    @Test
    fun persistentlyUnreadableTargetStaysUnverified() {
        repeat(2) { assertNull(sample(original, null)) }

        assertRecordedWithoutRetry(sample(original, null), "unverified")
    }

    @Test
    fun unreadableTargetInterruptsConsecutiveMissingReads() {
        val home = enter("app.HomeActivity", 2)
        assertNull(sample(home, false))
        assertNull(sample(home, null))

        assertRecordedWithoutRetry(sample(home, false), "unverified")
    }

    @Test
    fun missingTargetsOnDifferentLogicalPagesCannotConfirm() {
        assertNull(sample(enter("app.HomeActivity", 1), false))
        assertNull(sample(enter("app.FeedActivity", 1), false))

        assertRecordedWithoutRetry(sample(enter("app.FeedActivity", 2), false), "unverified")
    }

    @Test
    fun foreignPackageChangesWindowWithoutReadingTarget() {
        val external = enter("other.HomeActivity", 2, packageName = "other")

        val verification = check.sample(external, { true }) {
            error("Foreign window must not be inspected")
        }
        assertRecordedWithoutRetry(verification, "changed")
    }

    @Test
    fun protectedActivityChangesWindowWithoutReadingTarget() {
        val protected = enter("app.LoginActivity", 2)

        val verification = check.sample(protected, { false }) {
            error("Protected window must not be inspected")
        }
        assertRecordedWithoutRetry(verification, "changed")
    }

    private fun sample(window: AutoSkipWindow, visible: Boolean?) =
        check.sample(window, { true }) { visible }

    private fun enter(activity: String, id: Int, packageName: String = "app") =
        requireNotNull(tracker.observe(packageName, id, activity, stateChanged = true, windowsChanged = false))

    private fun refresh(): AutoSkipWindow {
        tracker.observe("", -1, "", stateChanged = false, windowsChanged = true)
        return requireNotNull(tracker.current)
    }

    private fun assertRecordedWithoutRetry(verification: AutoSkipClickVerification?, kind: String) {
        val result = requireNotNull(verification)
        val outcome = runAutoSkipVerificationFlow(originalResult, { result }) {
            error("Verification must not retry")
        }
        assertEquals(AutoSkipVerificationOutcome(originalResult.copy(message = result.message), false), outcome)
        assertEquals(kind, verificationKind(result.message))
    }
}
