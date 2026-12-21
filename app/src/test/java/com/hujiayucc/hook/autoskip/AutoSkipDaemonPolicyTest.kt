package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.utils.accessibilityComponentsEqual
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSkipDaemonPolicyTest {
    @Test
    fun repairPromptRequiresEnabledDaemonAndStaleStatus() {
        val now = 1_000_000L

        assertFalse(
            shouldPromptDaemonRepair(
                daemonEnabled = false,
                statusLastCheckAt = null,
                lastRepairAttemptAt = 0L,
                now = now
            )
        )
        assertFalse(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = now - 90_000L,
                lastRepairAttemptAt = 0L,
                now = now,
                statusSchemaVersion = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION
            )
        )
        assertTrue(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = now - 90_001L,
                lastRepairAttemptAt = 0L,
                now = now,
                statusSchemaVersion = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION
            )
        )
    }

    @Test
    fun repairPromptUpdatesFreshOlderDaemonSchema() {
        val now = 1_500_000L

        assertTrue(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = now,
                lastRepairAttemptAt = 0L,
                now = now,
                statusSchemaVersion = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION - 1
            )
        )
        assertFalse(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = now,
                lastRepairAttemptAt = 0L,
                now = now,
                statusSchemaVersion = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION
            )
        )
        assertFalse(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = now,
                lastRepairAttemptAt = now - 1L,
                now = now,
                statusSchemaVersion = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION - 1
            )
        )
    }

    @Test
    fun repairPromptCooldownSurvivesActivityRecreation() {
        val now = 2_000_000L

        assertFalse(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = null,
                lastRepairAttemptAt = now - 899_999L,
                now = now
            )
        )
        assertTrue(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = null,
                lastRepairAttemptAt = now - 900_000L,
                now = now
            )
        )
    }

    @Test
    fun clockRollbackDoesNotBlockRepairIndefinitely() {
        assertTrue(
            shouldPromptDaemonRepair(
                daemonEnabled = true,
                statusLastCheckAt = 2_000_000L,
                lastRepairAttemptAt = 2_000_000L,
                now = 1_000_000L
            )
        )
    }

    @Test
    fun accessibilityComponentAliasesAreEquivalent() {
        val full = "com.hujiayucc.hook/com.hujiayucc.hook.autoskip.AutoSkipAccessibilityService"
        val short = "com.hujiayucc.hook/.autoskip.AutoSkipAccessibilityService"

        assertTrue(accessibilityComponentsEqual(full, short))
        assertTrue(accessibilityComponentsEqual(short, full.uppercase()))
        assertFalse(accessibilityComponentsEqual(short, "com.other/.autoskip.AutoSkipAccessibilityService"))
    }

    @Test
    fun accessibilitySettingsLeaseSerializesAndReleases() {
        val root = Files.createTempDirectory("accessibility-settings-lock").toFile()
        try {
            val now = { 100_000L }
            val first = AccessibilitySettingsLease.acquire(
                directory = File(root, AccessibilitySettingsLease.LOCK_DIRECTORY_NAME),
                operation = "client_accessibility_enable",
                nowMillis = now,
                sleepMillis = {},
                timeoutMs = 0L
            )
            assertNotNull(first)

            val second = AccessibilitySettingsLease.acquire(
                directory = File(root, AccessibilitySettingsLease.LOCK_DIRECTORY_NAME),
                operation = "daemon_rebind",
                nowMillis = now,
                sleepMillis = {},
                timeoutMs = 0L
            )
            assertNull(second)
            assertEquals("client", File(root, "${AccessibilitySettingsLease.LOCK_DIRECTORY_NAME}/owner").readText())

            first?.close()
            val third = AccessibilitySettingsLease.acquire(
                directory = File(root, AccessibilitySettingsLease.LOCK_DIRECTORY_NAME),
                operation = "daemon_rebind",
                nowMillis = now,
                sleepMillis = {},
                timeoutMs = 0L
            )
            assertNotNull(third)
            third?.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun expiredAccessibilitySettingsLeaseCanBeReclaimed() {
        val root = Files.createTempDirectory("accessibility-settings-stale-lock").toFile()
        try {
            val lockDirectory = File(root, AccessibilitySettingsLease.LOCK_DIRECTORY_NAME)
            assertTrue(lockDirectory.mkdir())
            File(lockDirectory, "owner").writeText("daemon")
            File(lockDirectory, "token").writeText("old-token")
            File(lockDirectory, "leaseUntilSeconds").writeText("10")

            val lease = AccessibilitySettingsLease.acquire(
                directory = lockDirectory,
                operation = "client_accessibility_enable",
                nowMillis = { 20_000L },
                sleepMillis = {},
                timeoutMs = 0L
            )
            assertNotNull(lease)
            assertEquals("client", File(lockDirectory, "owner").readText())
            lease?.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun clockRollbackDoesNotLeaveSettingsLeaseActiveIndefinitely() {
        val root = Files.createTempDirectory("accessibility-settings-future-lock").toFile()
        try {
            val lockDirectory = File(root, AccessibilitySettingsLease.LOCK_DIRECTORY_NAME)
            assertTrue(lockDirectory.mkdir())
            File(lockDirectory, "owner").writeText("daemon")
            File(lockDirectory, "token").writeText("future-token")
            File(lockDirectory, "leaseUntilSeconds").writeText("10000")

            val lease = AccessibilitySettingsLease.acquire(
                directory = lockDirectory,
                operation = "client_accessibility_enable",
                nowMillis = { 20_000L },
                sleepMillis = {},
                timeoutMs = 0L
            )
            assertNotNull(lease)
            assertEquals("client", File(lockDirectory, "owner").readText())
            lease?.close()
        } finally {
            root.deleteRecursively()
        }
    }

}
