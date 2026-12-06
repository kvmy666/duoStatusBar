package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Every status the app stores must identify the process, its pid and the owning mode. */
class HookReporterStatusTest {

    @Before
    fun pinIdentity() {
        ProcessIdentity.forceForTest("com.android.systemui", 4321)
        RiveBindReport.resetForTest()
        IosV3Status.reset()
        IosV3Status.beta = false
    }

    @After
    fun releaseIdentity() {
        RiveBindReport.resetForTest()
        IosV3Status.reset()
        IosV3Status.beta = false
        ProcessIdentity.resetForTest()
    }

    @Test
    fun `the status line starts with process pid and owner`() {
        val line = hookStatusText(
            owner = BarOwner.IOS.tag,
            stage = 0,
            renderer = "none",
            attached = false,
            settings = null,
            riveAttempts = 0
        )
        assertTrue(
            "status does not start with identity + owner: $line",
            line.startsWith("process=com.android.systemui pid=4321 · owner=ios · ")
        )
        assertTrue(line.contains("stage=0"))
        assertTrue(line.contains("renderer=none"))
        assertTrue(line.contains("attached=false"))
        assertTrue(line.contains("riveAttempts=0"))
    }

    @Test
    fun `settings facts are appended unchanged after the identity`() {
        val settings = ModuleSettings.DEFAULT.copy(
            sizePercent = 90,
            offsetX = 3,
            splitIndicators = true,
            lockRing = true,
            indicatorsOffsetX = 4,
            edgePadding = 80,
            showPercent = false,
            revision = 12L
        )
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = settings,
            riveAttempts = 1
        )
        assertTrue(line.startsWith("process=com.android.systemui pid=4321 · owner=duo · "))
        assertTrue(line.contains("size=90%"))
        assertTrue(line.contains("offset=3dp"))
        assertTrue(line.contains("split=true"))
        assertTrue(line.contains("lock=true"))
        assertTrue(line.contains("icons=4dp"))
        assertTrue(line.contains("edge=80%"))
        assertTrue(line.contains("percent=false"))
        assertTrue(line.contains("rev=12"))
    }

    @Test
    fun `a rive bind reason is appended only when Rive failed to bind`() {
        val healthy = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0
        )
        assertTrue("healthy status must stay unchanged: $healthy", !healthy.contains("riveBind="))

        val failed = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Canvas",
            attached = true,
            settings = null,
            riveAttempts = 1,
            riveBind = "poll"
        )
        assertTrue("failed status: $failed", failed.startsWith("process=com.android.systemui pid=4321 · owner=duo · "))
        assertTrue(
            "failed status: $failed",
            failed.endsWith(" · riveBind=poll · hookCode=${BuildConfig.VERSION_CODE}")
        )
    }

    @Test
    fun `a recorded box failure is not printed below Rive stage`() {
        // DNY-NX9 20261130-171124: stage=0/useRive=false still printed the stale `riveBind=box`.
        RiveBindReport.beginAttempt()
        RiveBindReport.record("box", "box 0x0 shown=true")

        for (stage in listOf(0, 1)) {
            val line = hookStatusText(
                owner = BarOwner.DUO.tag,
                stage = stage,
                renderer = "none",
                attached = false,
                settings = null,
                riveAttempts = 0,
                riveBind = RiveBindReport.reasonForStage(stage)
            )
            assertFalse("stage $stage must not claim a Rive bind: $line", line.contains("riveBind="))
        }

        val stage2 = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Canvas",
            attached = true,
            settings = null,
            riveAttempts = 1,
            riveBind = RiveBindReport.reasonForStage(2)
        )
        assertTrue(
            "stage 2 keeps the failure: $stage2",
            stage2.endsWith(" · riveBind=box · hookCode=${BuildConfig.VERSION_CODE}")
        )
    }

    @Test
    fun `every owner tag is rendered`() {
        for (owner in BarOwner.entries) {
            val line = hookStatusText(
                owner = owner.tag,
                stage = 0,
                renderer = "none",
                attached = false,
                settings = null,
                riveAttempts = 0
            )
            assertTrue("owner ${owner.tag} missing: $line", line.contains("owner=${owner.tag}"))
        }
        assertEquals(3, BarOwner.entries.size)
    }

    @Test
    fun `the shared prefix is exactly what the status starts with`() {
        val prefix = hookStatusPrefix(BarOwner.DUO.tag)
        assertEquals("process=com.android.systemui pid=4321 · owner=duo · ", prefix)
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0
        )
        // The log line drops exactly this prefix; L adds the identity itself, so the log keeps one copy.
        assertEquals(
            "stage=2 · renderer=Rive · attached=true · riveAttempts=0 · hookCode=${BuildConfig.VERSION_CODE}",
            line.removePrefix(prefix)
        )
    }

    @Test
    fun `the hook version code is appended after the Rive facts`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Canvas",
            attached = true,
            settings = null,
            riveAttempts = 1,
            riveBind = "box"
        )
        assertTrue(
            "hookCode must be the last fact: $line",
            line.endsWith(" · riveBind=box · hookCode=${BuildConfig.VERSION_CODE}")
        )
        assertTrue(
            "hookCode must carry the running module build: $line",
            line.contains(" · hookCode=${BuildConfig.VERSION_CODE}")
        )
    }

    // R31: an inactive v3 runtime must not add the shared-header fact, so a beta-off OxygenOS status
    // stays byte-identical to the frozen shape even when the helper is consulted.
    @Test
    fun `an inactive v3 runtime leaves the compact status unchanged`() {
        IosV3Status.reset()
        assertFalse("v3 must be inactive for this test", IosV3Status.active)

        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0,
            v3SharedShadeQs = compactSharedShadeFlag()
        )
        assertFalse("inactive v3 must not print the field: $line", line.contains("v3SharedShadeQs="))
        assertEquals(
            "stage=2 · renderer=Rive · attached=true · riveAttempts=0 · hookCode=${BuildConfig.VERSION_CODE}",
            line.removePrefix(hookStatusPrefix(BarOwner.DUO.tag))
        )
    }

    @Test
    fun `a true shared flag is appended before hookCode`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0,
            v3SharedShadeQs = true
        )
        assertTrue(
            "the field must sit before the final hookCode: $line",
            line.contains(" · v3SharedShadeQs=true · hookCode=")
        )
        assertTrue("hookCode must stay last: $line", line.endsWith(" · hookCode=${BuildConfig.VERSION_CODE}"))
    }

    @Test
    fun `a false shared flag is stated explicitly`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0,
            v3SharedShadeQs = false
        )
        assertTrue("the false value must be printed: $line", line.contains("v3SharedShadeQs=false"))
        assertTrue("hookCode must stay last: $line", line.endsWith(" · hookCode=${BuildConfig.VERSION_CODE}"))
    }

    // R33: v3 is the only engine, so the helper gates on `active` only; the retired beta flag no
    // longer suppresses an active runtime's shared-shade fact.
    @Test
    fun `the compact shared flag follows the active runtime`() {
        IosV3Status.reset()
        IosV3Status.beta = false
        assertNull("inactive v3 must report no flag", compactSharedShadeFlag())

        IosV3Status.beta = true
        IosV3Status.active = true
        IosV3Status.sharedShadeQs = true
        assertEquals("active and shared must report true", true, compactSharedShadeFlag())

        IosV3Status.sharedShadeQs = false
        assertEquals("active and not shared must report false", false, compactSharedShadeFlag())

        // The beta flag is irrelevant now: an active v3 runtime still reports its fact.
        IosV3Status.sharedShadeQs = true
        IosV3Status.active = true
        IosV3Status.beta = false
        assertEquals("active is enough without beta", true, compactSharedShadeFlag())
    }

    // F4: the app must be able to explain a Canvas drawing instead of trusting the stored engine.
    @Test
    fun `a Duo Canvas renderer appends the renderer reason`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Canvas",
            attached = true,
            settings = null,
            riveAttempts = 0,
            rendererReason = DuoRenderTruth.NO_RIVE
        )
        assertEquals(
            "stage=2 · renderer=Canvas · attached=true · riveAttempts=0 · " +
                "rendererReason=p2_no_rive · hookCode=${BuildConfig.VERSION_CODE}",
            line.removePrefix(hookStatusPrefix(BarOwner.DUO.tag))
        )
    }

    // F4: null keeps the frozen shape, so the iOS and non-Duo statuses do not change.
    @Test
    fun `a null renderer reason keeps the status byte-identical`() {
        val line = hookStatusText(
            owner = BarOwner.IOS.tag,
            stage = 2,
            renderer = "Canvas",
            attached = true,
            settings = null,
            riveAttempts = 0,
            rendererReason = null
        )
        assertEquals(
            "stage=2 · renderer=Canvas · attached=true · riveAttempts=0 · hookCode=${BuildConfig.VERSION_CODE}",
            line.removePrefix(hookStatusPrefix(BarOwner.IOS.tag))
        )
    }

    // F4: only the Duo owner reports the reason, and only for a Canvas renderer.
    @Test
    fun `the status report adds the reason only for a Duo Canvas drawing`() {
        assertEquals(DuoRenderTruth.NO_RIVE, rendererReasonFor(BarOwner.DUO, "Canvas"))
        assertNull(rendererReasonFor(BarOwner.DUO, "Rive"))
        assertNull(rendererReasonFor(BarOwner.DUO, "none"))
        assertNull(rendererReasonFor(BarOwner.IOS, "Canvas"))
        assertNull(rendererReasonFor(BarOwner.NONE, "Canvas"))
    }

    // F4: the runtime's real reason wins; the phase fallback is only used when it has none.
    @Test
    fun `a real renderer reason wins over the phase fallback`() {
        assertEquals("init_failed", rendererReasonFor(BarOwner.DUO, "Canvas", "init_failed"))
        assertEquals("engine_canvas", rendererReasonFor(BarOwner.DUO, "Canvas", "engine_canvas"))
        assertEquals(
            "a blank real reason falls back to the phase reason",
            DuoRenderTruth.NO_RIVE,
            rendererReasonFor(BarOwner.DUO, "Canvas", "  ")
        )
        assertNull(rendererReasonFor(BarOwner.DUO, "Rive", "init_failed"))
        assertNull(rendererReasonFor(BarOwner.IOS, "Canvas", "init_failed"))
    }
}
