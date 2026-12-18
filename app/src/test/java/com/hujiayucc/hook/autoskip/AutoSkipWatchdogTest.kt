package com.hujiayucc.hook.autoskip

import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutoSkipWatchdogTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun generatedWatchdogParsesAsShellScript() {
        val result = runScript(readResource(WATCHDOG_RESOURCE), syntaxOnly = true)
        assertEquals(result.output, 0, result.exitCode)
    }

    @Test
    fun packageStopRestoreRequiresAbruptFreshServiceState() {
        assertTrue(runPackageStopRestoreCandidate())
        assertTrue(runPackageStopRestoreCandidate(heartbeatAt = 999_999_910_000L))
        assertFalse(runPackageStopRestoreCandidate(heartbeatAt = 999_999_909_000L))
        assertFalse(runPackageStopRestoreCandidate(accessibilityEnabled = false))
        assertFalse(runPackageStopRestoreCandidate(packageStopped = false))
        assertFalse(runPackageStopRestoreCandidate(healthConnected = false))
        assertFalse(runPackageStopRestoreCandidate(heartbeatAt = 1_000L))
        assertFalse(runPackageStopRestoreCandidate(lastConnectedAt = 0L))
    }

    @Test
    fun packageStopRestoreUsesTemporaryServiceStartToClearStoppedState() {
        val success = runFixture("clear-stopped-package", "true")
        assertEquals(success.output, 0, success.exitCode)

        val failure = runFixture("clear-stopped-package", "false")
        assertEquals(failure.output, 1, failure.exitCode)
    }

    @Test
    fun watchdogStatusPreservesSchemaAliasesAndJsonTypes() {
        val result = runFixture("status")
        assertEquals(result.output, 0, result.exitCode)
        val status = JSONObject(result.output)
        val version = AutoSkipDaemonManager.CURRENT_STATUS_SCHEMA_VERSION
        assertEquals(version, status.get("schemaVersion"))
        assertEquals(version, status.get("version"))
        assertTrue(status.getInt("pid") > 0)
        assertEquals(status.get("pid"), status.get("watchdogPid"))
        assertEquals("healthy", status.get("lastAction"))
        assertEquals("healthy", status.get("phase"))
        assertEquals("path \\ device said \"ready\"", status.get("reason"))
        assertEquals(0, status.get("servicePid"))
        assertEquals(true, status.get("serviceEnabled"))
        assertEquals(true, status.get("connected"))
        assertEquals(true, status.get("afterBound"))
        assertEquals(false, status.get("beforeBound"))
        assertEquals(3, status.get("heartbeatAgeSeconds"))
        assertEquals(1, status.get("recoverCount"))
        assertEquals(1234, status.get("lastRecoverAt"))
    }

    @Test
    fun watchdogObservesAccessibilityOnceAndDistinguishesBoundFromOtherSections() {
        val result = runFixture("observation")
        assertEquals(result.output, 0, result.exitCode)
        assertEquals(
            """
            fallback true false false true 1
            binding false true false false 1
            crashed true false true false 1
            dead true false false false 1
            compact false false true false 1
            multiline true false false true 1
            """.trimIndent(),
            result.output.trim()
        )
    }

    @Test
    fun watchdogHonorsConfigurationAndUserDisablement() {
        assertWatchdogTick(
            "status config_missing config_missing false false -1 0\nnext 30",
            "missing-config"
        )
        assertWatchdogTick(
            "status disabled daemon_disabled false false -1 0\nnext 60",
            "daemon-disabled"
        )
        for (scenario in listOf("no-grant", "expired", "clock-rollback", "elapsed-expired",
            "excessive-grant", "excessive-elapsed")) {
            assertWatchdogTick("status disabled daemon_disabled false false -1 0\nnext 60", scenario)
        }
        assertWatchdogTick(
            "acquire daemon rebind\nstatus disabled daemon_disabled false false -1 0\nrelease\nnext 20",
            "revoke-under-lock"
        )
        assertWatchdogTick(
            "status disabled_by_user disabled_by_user false false -1 0\nnext 20",
            "service-disabled"
        )
    }

    @Test
    fun watchdogChecksGraceBackoffAndRecoveryLimitBeforeChangingSettings() {
        assertWatchdogTick(
            "status startup_grace startup_grace true false 80 0\nnext 20",
            "startup-grace"
        )
        assertWatchdogTick(
            "status recovery_backoff recovery_backoff true false 80 1\nnext 20",
            "backoff"
        )
        assertWatchdogTick(
            "status recovery_limited recovery_limited true false 80 3\nnext 20",
            "limited"
        )
        assertWatchdogTick(
            "status recovery_limited recovery_limited false false 80 3\nnext 20",
            "stopped-package-limited"
        )
    }

    @Test
    fun watchdogOnlyReclaimsAnUnchangedExpiredLease() {
        val scenarios = mapOf(
            "active" to "original 1700000090",
            "expired" to "reclaimed",
            "renewed" to "original 1700000090",
            "replaced" to "replacement 1699999999"
        )
        for ((scenario, expected) in scenarios) {
            val result = runFixture("lease", scenario)
            assertEquals(result.output, 0, result.exitCode)
            assertEquals(scenario, expected, result.output.trim())
        }
    }

    @Test
    fun watchdogDoesNotReleaseOrChargeForALeaseItNeverAcquired() {
        assertWatchdogTick(
            "status rebind_suppressed_client client_settings_lock true false 80 0\nnext 20",
            "client-active"
        )
        assertWatchdogTick(
            """
            acquire daemon rebind
            status rebind_deferred_lock settings_lock_busy true false 80 0
            next 20
            """,
            "acquire-failed"
        )
    }

    @Test
    fun watchdogCountsWriteFailureButDefersBusyLockWithoutUsingQuota() {
        assertWatchdogTick(
            """
            acquire daemon rebind
            rebind
            release
            save 1
            status rebind_failed settings_write_rollback_conflict true false 80 1
            next 20
            """,
            "rollback-conflict"
        )
        assertWatchdogTick(
            """
            acquire daemon rebind
            rebind
            release
            status rebind_deferred_lock settings_lock_busy true false 80 0
            next 20
            """,
            "lock-busy"
        )
    }

    @Test
    fun watchdogVerifiesBothRecoveryModesUnderLeaseAndCountsEachAttemptOnce() {
        assertWatchdogTick(
            """
            acquire daemon rebind
            rebind
            verify
            release
            save 1
            status rebind_verified verified_connection_refreshed true true 0 1
            next 20
            """,
            "rebind"
        )
        assertWatchdogTick(
            """
            acquire daemon restore_stopped_package
            restore stopped package
            verify
            release
            save 1
            status package_stop_restore_verified verified_connection_refreshed true true 0 1
            next 20
            """,
            "stopped-package"
        )
    }

    @Test
    fun watchdogRechecksHealthAndUserChoiceWithoutRepeatingAnEarlierRecovery() {
        assertWatchdogTick(
            """
            acquire daemon rebind
            rebind
            verify
            release
            save 1
            status rebind_verified verified_connection_refreshed true true 0 1
            next 20
            status healthy fresh_bound_heartbeat true true 0 1
            next 20
            status disabled_by_user disabled_by_user false false -1 1
            next 20
            """,
            "recheck"
        )
    }

    @Test
    fun watchdogReleasesLeaseWhenRecoveryBecomesUnnecessary() {
        assertWatchdogTick(
            """
            acquire daemon rebind
            status healthy rebind_skipped_healthy true true 0 0
            release
            next 20
            """,
            "healthy-after-lock"
        )
        assertWatchdogTick(
            """
            acquire daemon rebind
            rebind
            status disabled_by_user service_disabled_before_rebind false false -1 0
            release
            next 20
            """,
            "disabled-before-rebind"
        )
    }

    @Test
    fun expiryDuringRecoveryCancelsWritesAndPreservesExternalChanges() {
        for (scenario in listOf("before-write", "after-remove", "external-change")) {
            val result = runFixture("expiry", scenario)
            assertEquals("$scenario: ${result.output}", 0, result.exitCode)
        }
    }

    private fun assertWatchdogTick(expected: String, scenario: String) {
        val result = runFixture("tick", scenario)
        assertEquals(result.output, 0, result.exitCode)
        assertEquals(expected.trimIndent(), result.output.trim())
    }

    private fun runPackageStopRestoreCandidate(
        accessibilityEnabled: Boolean = true,
        packageStopped: Boolean = true,
        healthConnected: Boolean = true,
        heartbeatAt: Long = 1_000_000_000_000L,
        lastConnectedAt: Long = 999_999_999_000L
    ): Boolean {
        val result = runFixture(
            "stopped-package-candidate",
            if (accessibilityEnabled) "1" else "0",
            packageStopped.toString(),
            healthConnected.toString(),
            heartbeatAt.toString(),
            lastConnectedAt.toString()
        )
        assertTrue(result.output, result.exitCode in 0..1)
        return result.exitCode == 0
    }

    private fun runFixture(name: String, vararg arguments: String): ShellResult {
        val source = readResource(WATCHDOG_RESOURCE)
        check(source.endsWith(ENTRY_POINT)) { "Generated watchdog entry point has changed" }
        val harness = source.removeSuffix(ENTRY_POINT) + "\n" +
            readResource("/watchdog/test-environment.sh") + "\n" +
            readResource("/watchdog/$name.sh")
        return runScript(harness, arguments.toList())
    }

    private fun runScript(
        source: String,
        arguments: List<String> = emptyList(),
        syntaxOnly: Boolean = false
    ): ShellResult {
        val directory = temporaryFolder.newFolder()
        val script = directory.resolve("watchdog.sh").apply { writeText(source) }
        val output = directory.resolve("output.txt")
        val command = buildList {
            add("/bin/sh")
            if (syntaxOnly) add("-n")
            add(script.absolutePath)
            addAll(arguments)
        }
        val process = ProcessBuilder(command)
            .directory(directory)
            .redirectErrorStream(true)
            .redirectOutput(output)
            .start()

        try {
            check(process.waitFor(10, TimeUnit.SECONDS)) { "Watchdog fixture timed out" }
            return ShellResult(process.exitValue(), output.readText())
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
            }
        }
    }

    private fun readResource(name: String): String =
        checkNotNull(javaClass.getResourceAsStream(name)) { "Missing test resource $name" }
            .bufferedReader().use { it.readText() }

    private data class ShellResult(val exitCode: Int, val output: String)

    private companion object {
        const val WATCHDOG_RESOURCE = "/raw/autoskip_watchdog.sh"
        const val ENTRY_POINT = "\nwatchdog_main \"\$@\"\n"
    }
}
