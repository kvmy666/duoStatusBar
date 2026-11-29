package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R24 addendum A: only a loaded/reporting module whose running and dump builds are this APK is FRESH.
 * A pending restart, a never-loaded module, an unreadable module and a not-reporting channel all wait;
 * none of them may be promoted to current-build evidence.
 */
class AutoReportEligibilityTest {

    private val version = "2.1.7"

    private fun health(
        state: ModuleState,
        runningVersion: String? = null
    ): ModuleHealth = ModuleHealth(
        state = state,
        loadedAt = 100L,
        appUpdatedAt = 50L,
        runningVersion = runningVersion
    )

    private fun freshness(
        state: ModuleState,
        runningVersion: String? = null,
        dumpBuild: String? = null
    ): BaselineFreshness =
        AutoReportEligibility.freshnessFor(health(state, runningVersion), dumpBuild, version)

    @Test
    fun `unreadable health is unknown`() {
        assertEquals(BaselineFreshness.UNKNOWN, AutoReportEligibility.freshnessFor(null, null, version))
    }

    @Test
    fun `a module that never loaded is not loaded`() {
        assertEquals(BaselineFreshness.NOT_LOADED, freshness(ModuleState.NEVER_LOADED))
    }

    @Test
    fun `a pending restart is stale`() {
        assertEquals(BaselineFreshness.STALE, freshness(ModuleState.NEEDS_RESTART))
    }

    @Test
    fun `a module that cannot report is not fresh`() {
        assertEquals(BaselineFreshness.UNKNOWN, freshness(ModuleState.NOT_REPORTING))
    }

    @Test
    fun `a loaded reporting module with this build is fresh`() {
        assertEquals(BaselineFreshness.FRESH, freshness(ModuleState.OK, runningVersion = version))
    }

    @Test
    fun `a loaded but disabled module is still fresh`() {
        assertEquals(BaselineFreshness.FRESH, freshness(ModuleState.DISABLED))
    }

    @Test
    fun `iOS-active and iOS-unsupported modules are fresh`() {
        assertEquals(BaselineFreshness.FRESH, freshness(ModuleState.IOS_ACTIVE))
        assertEquals(BaselineFreshness.FRESH, freshness(ModuleState.IOS_UNSUPPORTED))
    }

    @Test
    fun `a module running the previous build is stale`() {
        assertEquals(
            BaselineFreshness.STALE,
            freshness(ModuleState.OK, runningVersion = "2.1.6")
        )
    }

    @Test
    fun `a previous-build dump makes the module stale`() {
        assertEquals(
            BaselineFreshness.STALE,
            freshness(ModuleState.OK, runningVersion = version, dumpBuild = "2.1.6")
        )
    }

    @Test
    fun `an absent dump build does not contradict a loaded module`() {
        assertEquals(BaselineFreshness.FRESH, freshness(ModuleState.OK, runningVersion = version, dumpBuild = null))
        assertEquals(BaselineFreshness.FRESH, freshness(ModuleState.OK, runningVersion = version, dumpBuild = " "))
    }

    @Test
    fun `a live current-build status and dump are complete`() {
        assertTrue(complete(dump = "dump", dumpBuild = version))
        assertTrue("an older module with no dump version is still complete", complete(dumpBuild = null))
    }

    @Test
    fun `a fresh module without a dump is thin`() {
        assertFalse(complete(dump = ""))
        assertFalse(complete(status = ""))
    }

    @Test
    fun `a previous-build dump or a pending restart is thin`() {
        assertFalse(complete(dumpBuild = "2.1.6"))
        assertFalse(complete(updatePending = true))
    }

    @Test
    fun `a dead run's leftovers are thin`() {
        assertFalse(complete(live = false))
    }

    private fun complete(
        live: Boolean = true,
        status: String = "status",
        dump: String = "dump",
        dumpBuild: String? = version,
        updatePending: Boolean = false
    ): Boolean = AutoReportEligibility.evidenceComplete(
        evidenceLive = live,
        status = status,
        dump = dump,
        dumpBuild = dumpBuild,
        currentVersion = version,
        updatePending = updatePending
    )
}
