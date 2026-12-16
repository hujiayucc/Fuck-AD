package com.hujiayucc.hook.autoskip

import android.accessibilityservice.AccessibilityService
import com.hujiayucc.hook.R
import android.graphics.Point
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class AutoSkipEngine(
    private val service: AccessibilityService,
    private val errorReporter: (String, Throwable) -> Unit = { _, _ -> }
) {
    private val appContext = service.applicationContext
    private val repository = AutoSkipRuleRepository(appContext)
    private val clickExecutor = AutoSkipClickExecutor(service)
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "AutoSkipEngine").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val windows = AutoSkipWindowTracker()
    // These fields are accessed only by the serial evaluation executor.
    private var delayedClick: DelayedClick? = null
    private var matcherCache: MatcherCache? = null
    private val evaluationGate = LatestPendingGate<PendingEvaluation>()
    private val lastRuleClickAt = HashMap<String, Long>()
    private val lastAppClickAt = HashMap<String, Long>()
    @Volatile
    private var runtimeConfig = AutoSkipRuntimeConfig.disabled()
    private var lastEventKey = ""
    private var lastEventAt = 0L

    private val resetExecution: () -> Unit = {
        evaluationGate.clearPending()
        runCatching {
            executor.execute {
                if (delayedClick?.future?.cancel(false) == true) {
                    delayedClick = null
                    finishEvaluation()
                }
            }
        }
        Unit
    }

    init {
        SkipPolicy.invalidate = resetExecution
        executor.scheduleWithFixedDelay(
            {
                runCatching { AutoSkipSettings.runtimeConfig(appContext) }
                    .onSuccess { runtimeConfig = it }
                    .onFailure { error -> errorReporter("config", error) }
            },
            0L,
            CONFIG_REFRESH_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (executor.isShutdown || !isSupportedEvent(event.eventType)) return
        val previous = windows.current
        val window = windows.observe(
            event.packageName?.toString().orEmpty(),
            event.windowId,
            event.className?.toString().orEmpty(),
            stateChanged = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            windowsChanged = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        )
        if (previous !== windows.current) {
            lastEventKey = ""
            evaluationGate.clearPending()
            if (previous != null) cancelDelay(previous)
        }
        val config = runtimeConfig
        if (window == null || !config.shouldProcess(window.packageName)) return
        val now = SystemClock.uptimeMillis()
        val eventKey = event.eventType.toString()
        if (eventKey == lastEventKey && now - lastEventAt < MIN_EVENT_INTERVAL_MS) return
        lastEventKey = eventKey
        lastEventAt = now
        evaluationGate.offer(PendingEvaluation(window, config))?.let(::submitEvaluation)
    }

    private fun cancelDelay(previous: AutoSkipWindow) {
        runCatching {
            executor.execute {
                if (delayedClick?.window === previous && delayedClick?.future?.cancel(false) == true) {
                    delayedClick = null
                    finishEvaluation()
                }
            }
        }.onFailure { if (!executor.isShutdown) errorReporter("cancel_delay", it) }
    }

    fun shutdown() {
        if (SkipPolicy.invalidate === resetExecution) SkipPolicy.invalidate = null
        evaluationGate.clearPending()
        executor.shutdownNow()
        AutoSkipRuleRepository.clearMemoryCache()
    }

    fun trimMemory() {
        runCatching {
            executor.execute {
                lastRuleClickAt.clear()
                lastAppClickAt.clear()
                matcherCache = null
                AutoSkipRuleRepository.clearMemoryCache()
            }
        }.onFailure { if (!executor.isShutdown) errorReporter("trim_memory", it) }
    }

    private fun submitEvaluation(evaluation: PendingEvaluation) {
        if (executor.isShutdown) return
        runCatching {
            executor.execute {
                var deferred = false
                try {
                    if (evaluation.revision == SkipPolicy.revision) {
                        deferred = evaluateNow(evaluation.window, evaluation.runtimeConfig, evaluation.revision)
                    }
                } catch (error: Throwable) {
                    errorReporter("evaluate", error)
                } finally {
                    if (!deferred) finishEvaluation()
                }
            }
        }.onFailure { error ->
            finishEvaluation()
            if (!executor.isShutdown) errorReporter("schedule_evaluate", error)
        }
    }

    private fun finishEvaluation() {
        evaluationGate.complete()?.let(::submitEvaluation)
    }

    private fun activeRoot(window: AutoSkipWindow): AccessibilityNodeInfo? {
        if (executor.isShutdown || windows.current !== window) return null
        return service.rootInActiveWindow?.takeIf { windows.matches(window, it.packageName, it.windowId) }
    }

    private fun matcherFor(generation: Long): AutoSkipRuleMatcher {
        val metrics = appContext.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val cached = matcherCache
        if (cached != null && cached.generation == generation && cached.width == width && cached.height == height) {
            return cached.matcher
        }
        return AutoSkipRuleMatcher(width, height).also {
            matcherCache = MatcherCache(width, height, generation, it)
        }
    }

    /** Returns true when the delayed task owns completion of the evaluation gate. */
    private fun evaluateNow(window: AutoSkipWindow, config: AutoSkipRuntimeConfig, revision: Long): Boolean {
        if (!SkipPolicy.allowApp(appContext, window.packageName)) return false
        val root = activeRoot(window) ?: return false
        if (!config.shouldProcess(window.packageName)) return false
        val rules = repository.executableRules(window.packageName, window.activity, config.ruleDataGeneration)
        val matcher = matcherFor(config.ruleDataGeneration)
        val match = if (rules.isEmpty()) null else matcher.findMatch(root, rules)
        if (SkipPolicy.dry(appContext)) {
            if (revision == SkipPolicy.revision && !repository.isProtected(window.packageName, window.activity)) {
                SkipPolicy.latestPreview = buildString {
                    append(window.packageName).append(" · ")
                    if (match == null) {
                        append(if (rules.isEmpty()) appContext.getString(R.string.skip_extra_simulation_no_rules)
                            else appContext.getString(R.string.skip_extra_simulation_no_match))
                    } else {
                        val box = android.graphics.Rect().also { match.node.getBoundsInScreen(it) }
                        append(match.rule.name).append(" · ").append(match.node.className)
                        append(" ").append(box.toShortString()).append(" → ").append(match.points.firstOrNull())
                    }
                }
            }
            return false
        }
        if (match == null) return false
        val rule = match.rule
        if (match.node.windowId != window.id || windows.current !== window || !canClick(window.packageName, rule)) {
            return false
        }
        if (rule.delayMs <= 0L) {
            clickMatched(window, matcher, rule, match.points, config, revision)
            return false
        }
        val future = executor.schedule({
            delayedClick = null
            try {
                val currentMatch = revalidate(window, matcher, rule, config) ?: return@schedule
                if (canClick(window.packageName, rule)) {
                    clickMatched(window, matcher, rule, currentMatch.points, config, revision)
                }
            } catch (error: Throwable) {
                errorReporter("delayed_click", error)
            } finally {
                finishEvaluation()
            }
        }, rule.delayMs, TimeUnit.MILLISECONDS)
        delayedClick = DelayedClick(window, future)
        return true
    }

    private fun revalidate(
        window: AutoSkipWindow,
        matcher: AutoSkipRuleMatcher,
        rule: AutoSkipRule,
        config: AutoSkipRuntimeConfig
    ): AutoSkipMatchResult? {
        val root = activeRoot(window) ?: return null
        val latest = refreshRuntimeConfig("click_config") ?: return null
        if (latest != config || matcherFor(latest.ruleDataGeneration) !== matcher) return null
        val rules = repository.executableRules(window.packageName, window.activity, latest.ruleDataGeneration)
        if (!isRuleExecutionCurrent(config.ruleDataGeneration, latest, window.packageName, rule, rules)) return null
        return matcher.findMatch(root, listOf(rule))?.takeIf {
            !executor.isShutdown && it.node.windowId == window.id && windows.current === window
        }
    }

    private fun clickMatched(
        window: AutoSkipWindow,
        matcher: AutoSkipRuleMatcher,
        rule: AutoSkipRule,
        points: List<Point>,
        config: AutoSkipRuntimeConfig,
        revision: Long
    ) {
        if (revision != SkipPolicy.revision || SkipPolicy.dry(appContext)) return
        val result = clickExecutor.execute(
            rule,
            points,
            config,
            verifier = { verifyClickResult(matcher, rule, window) },
            asynchronousVerifier = AutoSkipAsyncVerifier { clickResult, verifier, retry ->
                scheduleVerifyResult(
                    VerificationContext(window.packageName, window.activity, rule, clickResult),
                    verifier,
                    retry
                )
            },
            nodeForAttempt = { point ->
                if (revision != SkipPolicy.revision || SkipPolicy.dry(appContext)) null
                else revalidate(window, matcher, rule, config)?.takeIf { point in it.points }?.node
            }
        )
        if (result.success) {
            markClickCooldown(window.packageName, rule)
        } else {
            recordClickResult(window.packageName, window.activity, rule, result)
        }
    }

    private fun refreshRuntimeConfig(stage: String): AutoSkipRuntimeConfig? {
        return runCatching { AutoSkipSettings.runtimeConfig(appContext) }
            .onSuccess { latestConfig -> runtimeConfig = latestConfig }
            .onFailure { error -> errorReporter(stage, error) }
            .getOrNull()
    }

    private fun scheduleVerifyResult(
        context: VerificationContext,
        verifier: () -> AutoSkipClickVerification,
        retry: (() -> AutoSkipExecutionResult?)?
    ) {
        runCatching {
            executor.schedule(
                {
                    runCatching { verifyScheduledResult(context, verifier, retry) }
                        .onFailure { error -> errorReporter("verify", error) }
                },
                VERIFY_DELAY_MS,
                TimeUnit.MILLISECONDS
            )
        }.onFailure { error ->
            recordClickResult(
                context.activePackageName,
                context.activity,
                context.rule,
                context.result.copy(message = "ok; verification schedule failed: ${error.javaClass.simpleName}")
            )
        }
    }

    private fun verifyScheduledResult(
        context: VerificationContext,
        verifier: () -> AutoSkipClickVerification,
        retry: (() -> AutoSkipExecutionResult?)?
    ) {
        val outcome = runAutoSkipVerificationFlow(context.result, verifier, retry)
        if (outcome.markCooldown) {
            markClickCooldown(context.activePackageName, context.rule)
        }
        outcome.resultToRecord?.let { result ->
            recordClickResult(context.activePackageName, context.activity, context.rule, result)
        }
    }

    private fun markClickCooldown(packageName: String, rule: AutoSkipRule) {
        val now = SystemClock.uptimeMillis()
        pruneClickCooldowns(now)
        lastAppClickAt[packageName] = now
        lastRuleClickAt[rule.id] = now
        boundCooldownEntries(lastRuleClickAt, MAX_RULE_COOLDOWN_ENTRIES)
    }

    private fun recordClickResult(
        activePackageName: String,
        activity: String,
        rule: AutoSkipRule,
        result: AutoSkipExecutionResult
    ) {
        AutoSkipSettings.recordHit(
            appContext,
            AutoSkipHitLog(
                time = System.currentTimeMillis(),
                packageName = activePackageName,
                activity = activity,
                ruleId = rule.id,
                ruleName = rule.name,
                executor = result.executor,
                x = result.point?.x ?: 0,
                y = result.point?.y ?: 0,
                result = result.message
            )
        )
    }

    private fun verifyClickResult(
        matcher: AutoSkipRuleMatcher,
        rule: AutoSkipRule,
        window: AutoSkipWindow
    ): AutoSkipClickVerification {
        val root = activeRoot(window) ?: return AutoSkipClickVerification(true, "ok; verified: window changed")
        val stillMatched = matcher.findMatch(root, listOf(rule)) != null
        return if (stillMatched) {
            AutoSkipClickVerification(false, "ok; verified: target still visible")
        } else {
            AutoSkipClickVerification(true, "ok; verified: target disappeared")
        }
    }

    private fun canClick(packageName: String, rule: AutoSkipRule): Boolean {
        val now = SystemClock.uptimeMillis()
        pruneClickCooldowns(now)
        val lastApp = lastAppClickAt[packageName] ?: 0L
        val cooldown = appContext.featurePrefs().getLong("cooldown:$packageName", APP_COOLDOWN_MS)
        if (lastApp != 0L && now - lastApp < cooldown) return false
        val lastRule = lastRuleClickAt[rule.id]
        if (lastRule != null) {
            if (now - lastRule < rule.cooldownMs) return false
            lastRuleClickAt.remove(rule.id)
        }
        return true
    }

    private fun pruneClickCooldowns(now: Long) {
        removeExpiredCooldownEntries(lastAppClickAt, now, 3_600_000L)
        boundCooldownEntries(lastRuleClickAt, MAX_RULE_COOLDOWN_ENTRIES)
    }

    private fun isSupportedEvent(eventType: Int): Boolean {
        return eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
    }

    private data class VerificationContext(
        val activePackageName: String,
        val activity: String,
        val rule: AutoSkipRule,
        val result: AutoSkipExecutionResult
    )

    private data class DelayedClick(val window: AutoSkipWindow, val future: ScheduledFuture<*>)

    private data class MatcherCache(
        val width: Int,
        val height: Int,
        val generation: Long,
        val matcher: AutoSkipRuleMatcher
    )

    private data class PendingEvaluation(
        val window: AutoSkipWindow,
        val runtimeConfig: AutoSkipRuntimeConfig,
        val revision: Long = SkipPolicy.revision
    )

    companion object {
        private const val CONFIG_REFRESH_INTERVAL_MS = 1_000L
        private const val MIN_EVENT_INTERVAL_MS = 250L
        private const val APP_COOLDOWN_MS = 3000L
        private const val VERIFY_DELAY_MS = 350L
        private const val MAX_RULE_COOLDOWN_ENTRIES = 1024
    }
}

internal fun removeExpiredCooldownEntries(
    entries: MutableMap<String, Long>,
    now: Long,
    durationMs: Long
) {
    entries.entries.removeAll { (_, timestamp) ->
        now < timestamp || now - timestamp >= durationMs
    }
}

internal fun boundCooldownEntries(entries: MutableMap<String, Long>, maxEntries: Int) {
    val retainedEntries = maxEntries.coerceAtLeast(0)
    while (entries.size > retainedEntries) {
        val oldestKey = entries.minByOrNull { (_, timestamp) -> timestamp }?.key ?: return
        entries.remove(oldestKey)
    }
}

internal fun isRuleExecutionCurrent(
    expectedGeneration: Long,
    currentConfig: AutoSkipRuntimeConfig,
    packageName: String,
    rule: AutoSkipRule,
    executableRules: List<AutoSkipRule>
): Boolean {
    if (currentConfig.ruleDataGeneration != expectedGeneration) return false
    if (!currentConfig.shouldProcess(packageName)) return false
    return executableRules.any { currentRule -> currentRule == rule }
}

internal data class AutoSkipVerificationOutcome(
    val resultToRecord: AutoSkipExecutionResult?,
    val markCooldown: Boolean
)

internal fun runAutoSkipVerificationFlow(
    originalResult: AutoSkipExecutionResult,
    verifier: () -> AutoSkipClickVerification,
    retry: (() -> AutoSkipExecutionResult?)?
): AutoSkipVerificationOutcome {
    val verification = runCatching { verifier() }.getOrElse { error ->
        AutoSkipClickVerification(true, "ok; verification failed: ${error.javaClass.simpleName}")
    }
    if (verification.accepted) {
        return AutoSkipVerificationOutcome(
            resultToRecord = originalResult.copy(message = verification.message),
            markCooldown = false
        )
    }
    val retryResult = retry?.invoke()
        ?: return AutoSkipVerificationOutcome(
            resultToRecord = originalResult.copy(message = verification.message),
            markCooldown = false
        )
    val retrySucceeded = retryResult.success
    return AutoSkipVerificationOutcome(
        resultToRecord = retryResult.takeUnless {
            retrySucceeded && it.message == VERIFICATION_SCHEDULED_MESSAGE
        },
        markCooldown = retrySucceeded
    )
}
