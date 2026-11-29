package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.diagnostics.CaptureSection
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProblemDetectorAddendumTest {

    private val draws =
        "process=com.android.systemui pid=1 · owner=duo · stage=2 · renderer=Rive · attached=true"
    private val notDrawing =
        "process=com.android.systemui pid=1 · owner=none · stage=0 · renderer=none · attached=false"
    private val cover =
        "1795877996991 process=com.android.systemui pid=2820 shade/QS coverage hook install failed: " +
            "NoSuchMethodError: com.android.systemui.shade.NotificationShadeWindowControllerImpl" +
            "#onShadeOrQsExpanded(java.lang.Boolean)#exact"
    private val panel =
        "1795877996996 process=com.android.systemui pid=2820 shade panel expansion lookup failed at " +
            "phase=panelType sdk=36 panelFallback=attach-order - panel owner falls back to attach order: " +
            "XposedHelpers\$ClassNotFoundError: java.lang.ClassNotFoundException: com\$android\$systemui\$shade\$PanelType"

    private fun inputs(
        status: String = "",
        moduleLog: String = "",
        moduleState: ModuleState? = ModuleState.OK,
        iosActive: Boolean = false,
        moduleLoadAt: Long = 0L,
        now: Long = 0L
    ) = ProblemInputs(
        status = status,
        moduleLog = moduleLog,
        moduleState = moduleState,
        moduleEnabled = true,
        duoEnabled = true,
        iosActive = iosActive,
        moduleLoadAt = moduleLoadAt,
        now = now,
        capture = RootCapture(
            "facts",
            listOf(CaptureSection("capture route", SectionState.PRESENT, "", "route=module_log"))
        )
    )

    private fun triggers(inputs: ProblemInputs): Set<String> =
        ProblemDetector.detect(inputs).map { "${it.type}|${it.location}" }.toSet()

    @Test
    fun `the optional shade hook is ignored while Duo draws`() {
        val found = triggers(inputs(status = draws, moduleLog = "$cover\n$panel"))
        assertFalse("hook|hook must not fire while stage=2 Rive is attached: $found", "hook|hook" in found)
    }

    @Test
    fun `the optional shade hook is ignored while iOS owns the bar`() {
        val found = triggers(inputs(status = notDrawing, moduleLog = cover, iosActive = true))
        assertFalse("hook|hook must not fire for an iOS-owned bar: $found", "hook|hook" in found)
    }

    @Test
    fun `the optional shade hook still triggers when nothing draws`() {
        val found = triggers(inputs(status = notDrawing, moduleLog = cover))
        assertTrue("nothing draws, so the fallback remains evidence: $found", "hook|hook" in found)
    }

    @Test
    fun `a genuine required hook failure still triggers`() {
        val found = triggers(inputs(status = draws, moduleLog = "DuoHook install failed: IllegalAccessError"))
        assertTrue("a required hook failure must stay a trigger: $found", "hook|hook" in found)
    }

    @Test
    fun `module report waits three minutes after a fresh load`() {
        val found = triggers(
            inputs(
                moduleState = ModuleState.NOT_REPORTING,
                moduleLoadAt = 1_000L,
                now = 1_000L + 179_999L
            )
        )
        assertFalse("a module that just loaded must not be called unreadable: $found", "module|report" in found)
    }

    @Test
    fun `module report fires after the grace window`() {
        val found = triggers(
            inputs(
                moduleState = ModuleState.NOT_REPORTING,
                moduleLoadAt = 1_000L,
                now = 1_000L + 180_000L
            )
        )
        assertTrue("after three minutes the state is still unreadable: $found", "module|report" in found)
    }

    @Test
    fun `an unreadable state waits the same grace`() {
        val before = triggers(inputs(moduleState = null, moduleLoadAt = 1_000L, now = 1_000L + 60_000L))
        val after = triggers(inputs(moduleState = null, moduleLoadAt = 1_000L, now = 1_000L + 181_000L))
        assertFalse("null state inside the grace: $before", "module|report" in before)
        assertTrue("null state after the grace: $after", "module|report" in after)
    }

    @Test
    fun `a historical attached line does not make the current bar drawn`() {
        val status = notDrawing + "\n" + "1795849134483 stage=2 · renderer=Rive · attached=true"
        val found = triggers(inputs(status = status, moduleLog = cover, iosActive = false))
        assertTrue("only the current status line counts: $found", "hook|hook" in found)
    }
}
