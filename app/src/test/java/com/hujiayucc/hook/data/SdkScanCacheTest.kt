package com.hujiayucc.hook.data

import org.junit.Assert.*
import org.junit.Test

class SdkScanCacheTest {
    private val cache = SdkScanCache("prefixes", "zh")
    private val stamp = PackageStamp(5_000_000_000, 123L)
    private val record = SdkScanRecord(stamp, "Example", listOf("test"))
    private val encoded = cache.encode(mapOf(
        "positive" to record, "negative" to record.copy(sdkIds = emptyList()), "removed" to record
    ))

    @Test fun preservesNegativeResultsAndDropsRemovedOrMissingPackages() {
        val installed = mapOf("positive" to stamp, "negative" to stamp, "new" to stamp)
        val reused = cache.reusable(encoded, installed)
        assertEquals(setOf("positive", "negative"), reused.keys)
        assertTrue(reused.getValue("negative").sdkIds.isEmpty())
        assertEquals(record, reused["positive"])
        assertEquals(setOf("new"), installed.keys - reused.keys)
    }

    @Test fun versionOrUpdateTimeChangeInvalidatesEvenANegativeHit() {
        val installed = mapOf(
            "positive" to stamp.copy(lastUpdateTime = 124L),
            "negative" to stamp.copy(versionCode = 2L)
        )
        assertTrue(cache.reusable(encoded, installed).isEmpty())
    }

    @Test fun languagePrefixChangesAndOldOrCorruptCachesForceRescan() {
        val installed = mapOf("positive" to stamp)
        assertTrue(SdkScanCache("new", "zh").reusable(encoded, installed).isEmpty())
        assertTrue(SdkScanCache("prefixes", "en").reusable(encoded, installed).isEmpty())
        assertTrue(cache.reusable("[]", installed).isEmpty())
        assertTrue(cache.reusable("bad", installed).isEmpty())
    }
}
