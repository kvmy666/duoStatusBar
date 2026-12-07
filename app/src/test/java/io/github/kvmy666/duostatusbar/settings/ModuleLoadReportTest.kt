package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.RootLogs
import io.github.kvmy666.duostatusbar.diagnostics.CaptureSection
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R27/logging-upgrade §4: the exact app-side `module load diagnosis` line, one value per token and a
 * closed reason set. The pure formatter is pinned token-for-token; [ModuleLoadReport.of] is proven to
 * stay guarded and factual when health is unreadable.
 */
class ModuleLoadReportTest {

    private val present = RootLogs.ModuleScope(true, true, "com.android.systemui", null)
    private val missing = RootLogs.ModuleScope(true, true, "com.other.app", null)

    @Test
    fun `loaded module prints a stamp age and reason none`() {
        val line = ModuleLoadReport.format(
            loadedAt = 1_000L,
            heartbeatAt = 900L,
            now = 2_000L,
            sdk = 35,
            lsposedInstalled = true,
            scope = present,
            framework = "lsposed",
            safeMode = false,
            cause = LoadCause.NOT_NEEDED
        )
        assertEquals(
            "module load diagnosis: loaded=yes stampAgeMs=1000 scope=present " +
                "framework=lsposed android=35 reason=none",
            line
        )
    }

    @Test
    fun `a stale clock never prints a negative stamp age`() {
        val line = ModuleLoadReport.format(
            loadedAt = 2_000L,
            heartbeatAt = 2_000L,
            now = 1_000L,
            sdk = 35,
            lsposedInstalled = true,
            scope = present,
            framework = "lsposed",
            safeMode = false,
            cause = LoadCause.NOT_NEEDED
        )
        assertTrue(line, line.contains("stampAgeMs=0 "))
    }

    @Test
    fun `not loaded prints a dash and the cause's closed reason`() {
        fun line(cause: LoadCause, safeMode: Boolean? = false): String = ModuleLoadReport.format(
            loadedAt = 0L,
            heartbeatAt = 0L,
            now = 2_000L,
            sdk = 34,
            lsposedInstalled = false,
            scope = missing,
            framework = "unknown",
            safeMode = safeMode,
            cause = cause
        )

        assertTrue(line(LoadCause.LSPOSED_MISSING), line(LoadCause.LSPOSED_MISSING).endsWith("reason=framework_unsupported"))
        assertTrue(line(LoadCause.NOT_ENABLED).endsWith("reason=user_disabled"))
        assertTrue(line(LoadCause.NOT_SCOPED).contains("scope=missing"))
        assertTrue(line(LoadCause.NOT_SCOPED).endsWith("reason=scope_missing"))
        assertTrue(line(LoadCause.ENABLE_OR_SCOPE_UNKNOWN).endsWith("reason=unknown"))
        assertTrue(line(LoadCause.NOT_ENABLED, safeMode = true).endsWith("reason=safe_mode"))
        assertTrue(line(LoadCause.NOT_ENABLED).contains("stampAgeMs=- "))
    }

    @Test
    fun `scoped but not loaded distinguishes a stale heartbeat from a missing stamp`() {
        assertEquals(
            "stale_stamp",
            ModuleLoadReport.reason(LoadCause.SCOPED_BUT_NOT_LOADED, 0L, 0L, 10_000L, false)
        )
        assertEquals(
            "stale_stamp",
            ModuleLoadReport.reason(LoadCause.SCOPED_BUT_NOT_LOADED, 0L, 1L, 200_000L, false)
        )
        assertEquals(
            "no_load_stamp",
            ModuleLoadReport.reason(LoadCause.SCOPED_BUT_NOT_LOADED, 0L, 9_000L, 10_000L, false)
        )
        assertEquals(
            "none",
            ModuleLoadReport.reason(LoadCause.NOT_NEEDED, 1L, 0L, 10_000L, false)
        )
    }

    @Test
    fun `scope state is present only for a queried enabled System UI row`() {
        assertEquals("present", ModuleLoadReport.scopeState(present))
        assertEquals("missing", ModuleLoadReport.scopeState(missing))
        assertEquals("unknown", ModuleLoadReport.scopeState(null))
        assertEquals("unknown", ModuleLoadReport.scopeState(RootLogs.ModuleScope(false, true, "com.android.systemui", null)))
        assertEquals("unknown", ModuleLoadReport.scopeState(RootLogs.ModuleScope(true, false, "com.android.systemui", null)))
        assertEquals("unknown", ModuleLoadReport.scopeState(RootLogs.ModuleScope(true, true, " ", null)))
        assertEquals("unknown", ModuleLoadReport.scopeState(RootLogs.ModuleScope(true, true, "unknown", null)))
    }

    @Test
    fun `framework follows the visible manager, then the capture loader word`() {
        assertEquals("lsposed", ModuleLoadReport.framework(true, "anything", loaded = false))
        assertEquals("lspatch", ModuleLoadReport.framework(false, "loader=LSPatch v1", loaded = false))
        assertEquals("vector", ModuleLoadReport.framework(false, "Vector 2.0 module", loaded = false))
        assertEquals("other", ModuleLoadReport.framework(null, "", loaded = true))
        assertEquals("unknown", ModuleLoadReport.framework(null, "", loaded = false))
    }

    @Test
    fun `framework prefers the installed fork table over the official probe`() {
        assertEquals(
            "vector",
            ModuleLoadReport.framework(false, "", loaded = false, installedFork = "vector")
        )
        assertEquals(
            "lsposed",
            ModuleLoadReport.framework(false, "Vector 2.0", loaded = false, installedFork = "lsposed")
        )
        assertEquals("unknown", ModuleLoadReport.framework(false, "", loaded = false))
    }

    @Test
    fun `format is idempotent token shape with the exact prefix`() {
        val line = ModuleLoadReport.format(
            loadedAt = 0L,
            heartbeatAt = 0L,
            now = 5_000L,
            sdk = 35,
            lsposedInstalled = false,
            scope = null,
            framework = "unknown",
            safeMode = null,
            cause = LoadCause.SCOPED_BUT_NOT_LOADED
        )
        assertTrue(line.startsWith("module load diagnosis: loaded=no stampAgeMs=- scope=unknown "))
        assertTrue(line.endsWith("framework=unknown android=35 reason=stale_stamp"))
        assertEquals(6, line.substringAfter("diagnosis: ").split(' ').size)
    }

    @Test
    fun `load proof with no stamp prints loaded yes and a dash age`() {
        val line = ModuleLoadReport.format(
            loadedAt = 0L,
            heartbeatAt = 0L,
            now = 10_000L,
            sdk = 35,
            lsposedInstalled = false,
            scope = null,
            framework = "unknown",
            safeMode = false,
            cause = LoadCause.NOT_NEEDED,
            loadProof = true
        )
        assertTrue(line, line.contains("loaded=yes stampAgeMs=- "))
        assertTrue(line, line.endsWith("reason=none"))
    }

    @Test
    fun `a non loaded not needed cause never prints none`() {
        assertEquals(
            "no_load_stamp",
            ModuleLoadReport.reason(LoadCause.NOT_NEEDED, 0L, 0L, 10_000L, false)
        )
        assertEquals(
            "stale_stamp",
            ModuleLoadReport.reason(LoadCause.NOT_NEEDED, 0L, 1L, 10_000L, false)
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModuleLoadReportTestContext {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `null health is a factual no-load line and never throws`() {
        val fresh = ModuleLoadReport.of(
            context = context,
            health = null,
            capture = null,
            captureText = "",
            captureFailure = null,
            moduleLoadAt = 0L,
            heartbeatAt = 0L,
            now = 1_000L
        )
        assertEquals(
            "module load diagnosis: loaded=no stampAgeMs=- scope=unknown " +
                "framework=unknown android=35 reason=no_load_stamp",
            fresh
        )

        val stale = ModuleLoadReport.of(
            context = context,
            health = null,
            capture = null,
            captureText = "loader=lspatch",
            captureFailure = "capture failed",
            moduleLoadAt = 5_000L,
            heartbeatAt = 0L,
            now = 10_000L
        )
        // A readable stamp is positive load proof even without a health read (the legacy code printed
        // `loaded=no reason=stale_stamp` here; the field bug was exactly that false negative).
        assertTrue(stale, stale.contains("loaded=yes stampAgeMs=5000 "))
        assertTrue(stale, stale.contains("framework=lspatch "))
        assertTrue(stale, stale.endsWith("reason=none"))
    }

    @Test
    fun `a live status alone proves the module loaded`() {
        val line = ModuleLoadReport.of(
            context = context,
            health = ModuleHealth(ModuleState.NEVER_LOADED, 0L, 0L),
            capture = null,
            captureText = "",
            captureFailure = null,
            moduleLoadAt = 0L,
            heartbeatAt = 0L,
            now = 10_000L,
            status = "process=com.android.systemui pid=1 · attached=true stage=2"
        )
        assertTrue(line, line.contains("loaded=yes stampAgeMs=- "))
        assertTrue(line, line.endsWith("reason=none"))
    }

    @Test
    fun `a fresh heartbeat alone proves the module loaded`() {
        val line = ModuleLoadReport.of(
            context = context,
            health = null,
            capture = null,
            captureText = "",
            captureFailure = null,
            moduleLoadAt = 0L,
            heartbeatAt = 9_000L,
            now = 10_000L
        )
        assertTrue(line, line.contains("loaded=yes stampAgeMs=1000 "))
        assertTrue(line, line.endsWith("reason=none"))
    }

    @Test
    fun `no proof keeps the never-loaded reason without a health read`() {
        val line = ModuleLoadReport.of(
            context = context,
            health = ModuleHealth(ModuleState.NEVER_LOADED, 0L, 0L),
            capture = null,
            captureText = "",
            captureFailure = null,
            moduleLoadAt = 0L,
            heartbeatAt = 0L,
            now = 10_000L,
            status = ""
        )
        assertTrue(line, line.contains("loaded=no stampAgeMs=- "))
        assertTrue(line, line.endsWith("reason=framework_unsupported"))
    }

    @Test
    fun `a safe-mode capture section wins the reason`() {
        val capture = RootCapture(
            "route=no privilege",
            listOf(
                CaptureSection("capture route", SectionState.PRESENT, "", "rootAttempted=false"),
                CaptureSection("safe mode", SectionState.PRESENT, "", "enabled")
            )
        )
        val line = ModuleLoadReport.of(
            context = context,
            health = ModuleHealth(ModuleState.NEVER_LOADED, 0L, 0L),
            capture = capture,
            captureText = capture.render(),
            captureFailure = null,
            moduleLoadAt = 0L,
            heartbeatAt = 0L,
            now = 1_000L
        )
        assertTrue(line, line.endsWith("reason=safe_mode"))
    }
}
