package com.hujiayucc.hook.autoskip

internal class LatestPendingGate<T> {
    private val lock = Any()
    private var active = false
    private var pending: T? = null

    fun offer(value: T): T? = synchronized(lock) {
        if (!active) {
            active = true
            value
        } else {
            pending = value
            null
        }
    }

    /** A speculative launch scan must never replace a queued accessibility event. */
    fun offerIfIdle(value: T): T? = synchronized(lock) {
        if (active) return@synchronized null
        active = true
        value
    }

    fun complete(): T? = synchronized(lock) {
        pending.also { next ->
            pending = null
            if (next == null) active = false
        }
    }

    fun clearPending() {
        synchronized(lock) {
            pending = null
        }
    }
}

internal fun nextRuleGeneration(current: Long): Long {
    return if (current == Long.MAX_VALUE) 1L else current + 1L
}

internal class GenerationCache<T : Any> {
    private val lock = Any()
    private var generation: Long? = null
    private var owner: Any? = null
    private var value: T? = null

    fun getOrBuild(currentGeneration: Long, source: Any? = null, build: (Long) -> T): T = synchronized(lock) {
        val cached = value
        if (generation == currentGeneration && owner === source && cached != null) return@synchronized cached
        build(currentGeneration).also { built ->
            generation = currentGeneration
            owner = source
            value = built
        }
    }

    fun clear() {
        synchronized(lock) {
            generation = null
            owner = null
            value = null
        }
    }
}
