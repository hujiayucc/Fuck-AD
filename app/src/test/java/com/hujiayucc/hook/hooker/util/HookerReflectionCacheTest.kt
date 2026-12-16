package com.hujiayucc.hook.hooker.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HookerReflectionCacheTest {
    private class Example {
        fun load() = Unit
        fun load(arg: Int) = arg
        fun distinct(arg: String) = arg
    }

    @Test
    fun explicitSignaturesAreIndependentOfReflectionOrder() {
        val target = Example::class.java
        assertEquals(0, HookerReflectionCache.exactMethod(target, "load", emptyList()).parameterCount)
        assertEquals(1, HookerReflectionCache.exactMethod(target, "load", listOf(Integer.TYPE)).parameterCount)
        assertNull(HookerReflectionCache.uniqueMethod(target, "load"))
        assertNull(HookerReflectionCache.uniqueMethod(target, "missing"))
        assertEquals("distinct", HookerReflectionCache.uniqueMethod(target, "distinct")?.name)
    }
}
