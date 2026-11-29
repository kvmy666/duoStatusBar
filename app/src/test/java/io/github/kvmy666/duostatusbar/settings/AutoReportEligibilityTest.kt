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
    fun `a loaded but disabled module is unknown not fresh`() {
        // A module with both Duo and iOS off may have a blank status; it is not proof of this build.
        assertEquals(BaselineFreshness.UNKNOWN, freshness(ModuleState.DISABLED))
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
    }

    @Test
    fun `a dump without a version header is not proof of this build`() {
        assertFalse("a markerless dump is thin", complete(dumpBuild = null))
        assertFalse("a blank version is thin", complete(dumpBuild = " "))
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

    @Test
    fun `only a loaded reporting module is asked for a fresh snapshot`() {
        assertFalse("unreadable health proves nothing", AutoReportEligibility.shouldRefresh(null))
        assertFalse(AutoReportEligibility.shouldRefresh(health(ModuleState.NEVER_LOADED)))
        assertFalse(AutoReportEligibility.shouldRefresh(health(ModuleState.NEEDS_RESTART)))
        assertFalse(AutoReportEligibility.shouldRefresh(health(ModuleState.NOT_REPORTING)))
        assertTrue(AutoReportEligibility.shouldRefresh(health(ModuleState.OK)))
        assertFalse(
            "a disabled module must not be asked for a snapshot as if it were fresh",
            AutoReportEligibility.shouldRefresh(health(ModuleState.DISABLED))
        )
        assertTrue(AutoReportEligibility.shouldRefresh(health(ModuleState.IOS_ACTIVE)))
        assertTrue(AutoReportEligibility.shouldRefresh(health(ModuleState.IOS_UNSUPPORTED)))
    }

    @Test
    fun `a thin detail names the real freshness reason`() {
        assertEquals(
            "evidence-thin:not-loaded",
            AutoReportEligibility.deferDetail(BaselineFreshness.NOT_LOADED, false, null)
        )
        assertEquals(
            "evidence-thin:stale",
            AutoReportEligibility.deferDetail(BaselineFreshness.STALE, false, null)
        )
        assertEquals(
            "evidence-thin:unknown",
            AutoReportEligibility.deferDetail(BaselineFreshness.UNKNOWN, false, null)
        )
        assertEquals(
            "evidence-thin:fresh-no-dump",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null)
        )
        assertEquals(
            "a complete collection is not thin",
            "",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, true, null)
        )
    }

    @Test
    fun `a fresh thin detail names the specific cause`() {
        assertEquals(
            "evidence-thin:fresh-dead-evidence",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null, "dead-evidence")
        )
        assertEquals(
            "evidence-thin:fresh-status-blank",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null, "status-blank")
        )
        assertEquals(
            "evidence-thin:fresh-dump-blank",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null, "dump-blank")
        )
        assertEquals(
            "evidence-thin:fresh-dump-previous-build",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null, "dump-previous-build")
        )
        assertEquals(
            "evidence-thin:fresh-update-pending",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null, "update-pending")
        )
        assertEquals(
            "an empty cause keeps the legacy token",
            "evidence-thin:fresh-no-dump",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, null, "")
        )
    }

    @Test
    fun `a failed health or snapshot read is appended to the thin detail`() {
        assertEquals(
            "evidence-thin:not-loaded:IllegalStateException",
            AutoReportEligibility.deferDetail(
                BaselineFreshness.NOT_LOADED,
                false,
                "IllegalStateException"
            )
        )
        assertEquals(
            "evidence-thin:fresh-no-dump:IOException",
            AutoReportEligibility.deferDetail(BaselineFreshness.FRESH, false, "IOException")
        )
    }

    @Test
    fun `a fresh thin pulse only re-checks when a baseline or queue is owed`() {
        assertTrue(
            "an unpaid baseline is owed",
            AutoReportEligibility.shouldRecheckBaseline(BaselineFreshness.FRESH, true, false)
        )
        assertTrue(
            "a queued problem is owed",
            AutoReportEligibility.shouldRecheckBaseline(BaselineFreshness.FRESH, false, true)
        )
        assertFalse(
            "a fresh thin pulse with nothing owed must not chain forever",
            AutoReportEligibility.shouldRecheckBaseline(BaselineFreshness.FRESH, false, false)
        )
        assertFalse(
            "a non-fresh module waits for a trigger, not a re-check",
            AutoReportEligibility.shouldRecheckBaseline(BaselineFreshness.STALE, true, true)
        )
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
