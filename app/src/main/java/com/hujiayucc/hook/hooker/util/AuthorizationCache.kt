package com.hujiayucc.hook.hooker.util

import com.hujiayucc.hook.author.JwtUtils
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class AuthorizationCache(
    private val now: () -> Long,
    private val verify: () -> JwtUtils.Authorization
) {
    private data class Lease(val revision: Long, val status: JwtUtils.Status, val expiresAt: Long)

    private val revision = AtomicLong()
    private val verifying = AtomicBoolean()
    @Volatile private var cached: Lease? = null

    fun invalidate() {
        revision.incrementAndGet()
        cached = null
    }

    fun guarded(action: () -> Unit): () -> Unit {
        val scheduled = revision.get()
        return {
            if (scheduled == revision.get() && status() == JwtUtils.Status.AUTHORIZED) action()
        }
    }

    fun status(): JwtUtils.Status {
        val start = revision.get()
        val time = now()
        cached?.let { lease ->
            val sameCredentials = lease.revision == start
            val authorized = lease.status == JwtUtils.Status.AUTHORIZED
            if (AuthCachePolicy.canReuse(sameCredentials, authorized, lease.expiresAt, time)) {
                return JwtUtils.Status.AUTHORIZED
            }
            if (sameCredentials) {
                if (authorized) return JwtUtils.Status.EXPIRED
                if (lease.status != JwtUtils.Status.UNAVAILABLE || time < lease.expiresAt) return lease.status
            }
        }
        // Signature providers may cause hooked class loaders to re-enter this method.
        if (!verifying.compareAndSet(false, true)) return JwtUtils.Status.UNAVAILABLE
        try {
            val decision = try {
                verify()
            } catch (_: Exception) {
                JwtUtils.Authorization(JwtUtils.Status.UNAVAILABLE)
            }
            if (revision.get() != start) return JwtUtils.Status.UNAVAILABLE
            val lifetime = if (decision.status == JwtUtils.Status.UNAVAILABLE) 2L else decision.remainingSeconds
            val status = if (decision.status == JwtUtils.Status.AUTHORIZED && lifetime <= 0L) {
                JwtUtils.Status.EXPIRED
            } else decision.status
            cached = Lease(start, status, time + lifetime)
            return status
        } finally {
            verifying.set(false)
        }
    }
}
