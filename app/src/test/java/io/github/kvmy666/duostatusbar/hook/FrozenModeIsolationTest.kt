package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R36b-P1: [featureSetForFrozen] must describe only the frozen owner's runtime. The live settings may
 * still drive that owner's non-mode features, but they can never switch the owner without a restart.
 */
class FrozenModeIsolationTest {

    private val duoOn = ModuleSettings.DEFAULT.copy(enabled = true, iosMode = false)
    private val iosOn = ModuleSettings.DEFAULT.copy(enabled = false, iosMode = true)

    private fun frozen(settings: ModuleSettings, owner: BarOwner): FeatureSet =
        featureSetForFrozen(
            settings = settings,
            adbOverride = null,
            iosDrawingReady = true,
            frozen = owner
        )

    @Test
    fun `a frozen ios owner carries only the shared panel registration`() {
        val features = frozen(iosOn, BarOwner.IOS)
        assertEquals(BarOwner.IOS, features.owner)
        assertTrue(features.duo.isEmpty())
        assertTrue(features.iosRuntime)
        assertFalse(features.duoRuntime)
        assertEquals(setOf(DuoRegistration.PANEL_EXPANSION), duoRegistrationsFor(features))
    }

    @Test
    fun `a frozen duo owner carries the duo set and no ios membership`() {
        val features = frozen(duoOn, BarOwner.DUO)
        assertEquals(BarOwner.DUO, features.owner)
        assertTrue(features.duo.isNotEmpty())
        assertTrue(features.duoRuntime)
        assertFalse(features.iosRuntime)
        assertTrue(DuoFeature.RING in features.duo)

        val registrations = duoRegistrationsFor(features)
        assertTrue(DuoRegistration.STATUS_LAYOUT in registrations)
        assertEquals(duoRegistrationsFor(featureSetFor(duoOn, null, true, false)), registrations)
    }

    @Test
    fun `a frozen off owner carries empty owner features and registrations`() {
        val features = frozen(ModuleSettings.DEFAULT, BarOwner.NONE)
        assertEquals(BarOwner.NONE, features.owner)
        assertTrue(features.duo.isEmpty())
        assertFalse(features.duoRuntime)
        assertFalse(features.iosRuntime)
        assertTrue(duoRegistrationsFor(features).isEmpty())
    }

    @Test
    fun `a frozen duo owner ignores settings that now request ios`() {
        // The live settings say iOS (enabled=false, ios_mode=true), but the process froze Duo.
        val features = frozen(iosOn, BarOwner.DUO)
        assertEquals(BarOwner.DUO, features.owner)
        assertTrue(features.duoRuntime)
        assertFalse(features.iosRuntime)
        assertTrue(features.duo.isNotEmpty())
    }

    @Test
    fun `a frozen ios owner ignores settings that now request duo`() {
        val features = frozen(duoOn, BarOwner.IOS)
        assertEquals(BarOwner.IOS, features.owner)
        assertTrue(features.iosRuntime)
        assertFalse(features.duoRuntime)
        assertTrue(features.duo.isEmpty())
    }

    @Test
    fun `the frozen duo renderer still follows the override and engine settings`() {
        val rive = featureSetForFrozen(duoOn, null, true, BarOwner.DUO)
        assertEquals(DuoRenderer.RIVE, rive.renderer)

        val canvasEngine = featureSetForFrozen(
            duoOn.copy(engineMode = DuoPrefs.ENGINE_CANVAS),
            null,
            true,
            BarOwner.DUO
        )
        assertEquals(DuoRenderer.CANVAS, canvasEngine.renderer)

        val canvasOverride = featureSetForFrozen(duoOn, DuoGuard.ICONS_ONLY, true, BarOwner.DUO)
        assertEquals(DuoRenderer.CANVAS, canvasOverride.renderer)

        val riveOverride = featureSetForFrozen(duoOn, DuoGuard.RIVE, true, BarOwner.DUO)
        assertEquals(DuoRenderer.RIVE, riveOverride.renderer)

        // The adb kill switch does not change a frozen owner; it only chooses the renderer for Duo.
        val offOverride = featureSetForFrozen(duoOn, DuoGuard.OFF, true, BarOwner.DUO)
        assertEquals(BarOwner.DUO, offOverride.owner)
        assertEquals(DuoRenderer.RIVE, offOverride.renderer)
    }
}
