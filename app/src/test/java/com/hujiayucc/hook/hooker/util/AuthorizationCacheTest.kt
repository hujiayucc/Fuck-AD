package com.hujiayucc.hook.hooker.util

import com.hujiayucc.hook.author.JwtUtils
import org.junit.Assert.*
import org.junit.Test

class AuthorizationCacheTest {
    @Test fun repeatedCallsUseOneVerificationUntilInvalidated() {
        var checks = 0
        var now = 10L
        val cache = AuthorizationCache({ now }) {
            checks++
            JwtUtils.Authorization(JwtUtils.Status.AUTHORIZED, 5L)
        }
        repeat(100) { assertEquals(JwtUtils.Status.AUTHORIZED, cache.status()) }
        now = 15L
        assertEquals(JwtUtils.Status.EXPIRED, cache.status())
        assertEquals(1, checks)
        cache.invalidate()
        assertEquals(JwtUtils.Status.AUTHORIZED, cache.status())
        assertEquals(2, checks)
    }

    @Test fun queuedActionsDoNotSurviveExpiryOrAChangeOfIdentity() {
        var now = 10L
        val cache = AuthorizationCache({ now }) { JwtUtils.Authorization(JwtUtils.Status.AUTHORIZED, 2L) }
        var count = 0
        val old = cache.guarded { count++ }
        old()
        now = 12L
        old()
        cache.invalidate()
        old()
        assertEquals(1, count)
        cache.guarded { count++ }.invoke()
        assertEquals(2, count)
    }

    @Test fun transientReadFailuresAreThrottledAndRetried() {
        var checks = 0
        var now = 1L
        val cache = AuthorizationCache({ now }) {
            checks++
            if (checks == 1) error("unavailable")
            JwtUtils.Authorization(JwtUtils.Status.AUTHORIZED, 30L)
        }
        repeat(25) { assertEquals(JwtUtils.Status.UNAVAILABLE, cache.status()) }
        assertEquals(1, checks)
        now += 2L
        assertEquals(JwtUtils.Status.AUTHORIZED, cache.status())
        assertEquals(2, checks)
    }

    @Test fun reentrantVerificationAndConcurrentLogoutFailClosed() {
        lateinit var cache: AuthorizationCache
        var signedOut = false
        cache = AuthorizationCache({ 0L }) {
            if (signedOut) JwtUtils.Authorization(JwtUtils.Status.SIGNED_OUT) else {
                assertEquals(JwtUtils.Status.UNAVAILABLE, cache.status())
                signedOut = true
                cache.invalidate()
                JwtUtils.Authorization(JwtUtils.Status.AUTHORIZED, 5L)
            }
        }
        assertEquals(JwtUtils.Status.UNAVAILABLE, cache.status())
        assertEquals(JwtUtils.Status.SIGNED_OUT, cache.status())
    }
}
