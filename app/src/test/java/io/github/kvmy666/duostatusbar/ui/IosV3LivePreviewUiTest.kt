package io.github.kvmy666.duostatusbar.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The per-surface iOS live-preview screen. It asserts text and callbacks only, never glyph pixels, so
 * the AndroidView Canvas glyphs stay replaceable without breaking the test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class IosV3LivePreviewUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `simple mode renders the header, surfaces, recommended zone and live values`() {
        compose.setContent {
            var settings by remember { mutableStateOf(DuoSettings(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE)) }
            IosV3LivePreviewScreen(
                settings = settings,
                onUpdate = { settings = it },
                onBack = {},
                moduleDump = ""
            )
        }

        compose.onNodeWithText("iOS layout preview").assertIsDisplayed()
        compose.onNodeWithText("Home").assertExists()
        compose.onNodeWithText("Lock screen").assertExists()
        compose.onNodeWithText("Shade").assertExists()
        compose.onNodeWithText("Quick Settings").assertExists()
        compose.onNodeWithText("Recommended here").assertExists()
        compose.onNodeWithText("Block placement").assertExists()
        compose.onNodeWithText("X: +0 dp").assertExists()
        compose.onNodeWithText("Y: +0 dp").assertExists()
        compose.onNodeWithText("Back to recommended").assertExists()
    }

    @Test
    fun `advanced mode shows the piece controls and both measured-on-device gap rows`() {
        compose.setContent {
            var settings by remember { mutableStateOf(DuoSettings(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE)) }
            IosV3LivePreviewScreen(
                settings = settings,
                onUpdate = { settings = it },
                onBack = {},
                moduleDump = ""
            )
        }

        // The editor's layout-mode chips are the only control; both are visible and Advanced is picked directly.
        compose.onNodeWithText("Simple").assertExists()
        compose.onNodeWithText("Advanced").assertExists().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Signal - Wi-Fi: measured on device").assertExists()
        compose.onNodeWithText("Wi-Fi - Battery: measured on device").assertExists()
        assertTrue(compose.onAllNodesWithText("measured on device", substring = true).fetchSemanticsNodes().size >= 2)
        assertTrue(compose.onAllNodesWithText("Signal", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Wi-Fi", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Battery", substring = true).fetchSemanticsNodes().isNotEmpty())

        // Advanced sizes each piece; the whole-block size slider belongs to simple mode only.
        assertTrue(
            "advanced mode must not show the block-size slider",
            compose.onAllNodesWithText("Block size", substring = true).fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            "advanced mode must show the per-piece size slider",
            compose.onAllNodesWithText("Piece size", substring = true).fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun `back to recommended resets every placement and keeps the mode`() {
        var latest = DuoSettings(
            iosV3Mode = DuoPrefs.IOS_V3_ADVANCED,
            iosV3HomeX = 37,
            iosV3HomeY = -12,
            iosV3HomeScale = 140,
            iosV3CellX = 9,
            iosV3BatteryScale = 130
        )
        compose.setContent {
            var settings by remember { mutableStateOf(latest) }
            IosV3LivePreviewScreen(
                settings = settings,
                onUpdate = {
                    latest = it
                    settings = it
                },
                onBack = {},
                moduleDump = ""
            )
        }

        compose.onNodeWithText("Back to recommended").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(DuoPrefs.IOS_V3_ADVANCED, latest.iosV3Mode)
        for (surface in IosV3PreviewSurface.entries) {
            assertEquals(IosV3SurfacePlacement(0, 0, 100), surfacePlacement(latest, surface))
        }
        for (piece in IosV3PreviewPiece.entries) {
            assertEquals(IosV3PiecePlacement(piece), piecePlacement(latest, piece))
        }
    }

    @Test
    fun `a shared shade header disables only shade and explains why`() {
        compose.setContent {
            IosV3LivePreviewScreen(
                settings = DuoSettings(),
                onUpdate = {},
                onBack = {},
                moduleDump = "",
                sharedShadeQs = true
            )
        }

        compose.onNodeWithText("Shade").assertExists().assertIsNotEnabled()
        compose.onNodeWithText("Quick Settings").assertIsEnabled()
        compose.onNodeWithText(
            "On this phone the shade and Quick Settings share one header - use the Quick Settings controls"
        ).assertIsDisplayed()
    }

    @Test
    fun `shade stays enabled when the header is not shared`() {
        compose.setContent {
            IosV3LivePreviewScreen(
                settings = DuoSettings(),
                onUpdate = {},
                onBack = {},
                moduleDump = "",
                sharedShadeQs = false
            )
        }

        compose.onNodeWithText("Shade").assertIsEnabled()
        compose.onNodeWithText("Quick Settings").assertIsEnabled()
        assertTrue(
            "the shared-header explanation must only appear when the header is shared",
            compose.onAllNodesWithText("share one header", substring = true)
                .fetchSemanticsNodes()
                .isEmpty()
        )
    }

    @Test
    fun `back invokes the parent callback`() {
        var backCount = 0
        compose.setContent {
            IosV3LivePreviewScreen(
                settings = DuoSettings(),
                onUpdate = {},
                onBack = { backCount++ },
                moduleDump = ""
            )
        }

        compose.onNodeWithText("Back").performClick()
        assertEquals(1, backCount)
    }

    @Test
    fun `scale slider writes the selected surface after a tab switch, not home`() {
        var latest by mutableStateOf(DuoSettings(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE))
        compose.setContent {
            CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                IosV3LivePreviewScreen(
                    settings = latest,
                    onUpdate = { latest = it },
                    onBack = {},
                    moduleDump = ""
                )
            }
        }

        // Simple mode has X (0), Y (1) and Block size (2); drive the glass pointer path, not
        // semantics. Touching HOME first starts that slider's pointer coroutine, which is the state
        // the device is in when the user switches tabs: the stale callback only shows up afterwards.
        val homeScale = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[2]
        homeScale.performScrollTo()
        homeScale.performTouchInput {
            click(Offset(width * 0.25f, height / 2f))
        }
        compose.waitForIdle()
        assertNotEquals("sanity: HOME's own scale slider still works", 100, latest.iosV3HomeScale)

        compose.onNodeWithText("Back to recommended").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("reset before the tab switch", 100, latest.iosV3HomeScale)

        compose.onNodeWithText("Lock screen").performScrollTo().performClick()
        compose.waitForIdle()

        val scaleSlider = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[2]
        scaleSlider.performScrollTo()
        scaleSlider.performTouchInput {
            click(Offset(width * 0.75f, height / 2f))
        }
        compose.waitForIdle()

        assertNotEquals(
            "the selected surface's scale must move",
            100,
            latest.iosV3KeyguardScale
        )
        assertEquals("home must not move from a keyguard slider", 100, latest.iosV3HomeScale)
    }

    @Test
    fun `x slider on the lock screen writes keyguard x, not home x`() {
        var latest by mutableStateOf(DuoSettings(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE))
        compose.setContent {
            CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                IosV3LivePreviewScreen(
                    settings = latest,
                    onUpdate = { latest = it },
                    onBack = {},
                    moduleDump = ""
                )
            }
        }

        // Start HOME's X pointer coroutine, then reset so the boundary is unambiguous.
        val homeX = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[0]
        homeX.performScrollTo()
        homeX.performTouchInput {
            click(Offset(width * 0.25f, height / 2f))
        }
        compose.waitForIdle()
        assertNotEquals("sanity: HOME's own X slider still works", 0, latest.iosV3HomeX)

        compose.onNodeWithText("Back to recommended").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("reset before the tab switch", 0, latest.iosV3HomeX)

        compose.onNodeWithText("Lock screen").performScrollTo().performClick()
        compose.waitForIdle()

        val xSlider = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[0]
        xSlider.performScrollTo()
        xSlider.performTouchInput {
            click(Offset(width * 0.75f, height / 2f))
        }
        compose.waitForIdle()

        assertNotEquals("the selected surface's X must move", 0, latest.iosV3KeyguardX)
        assertEquals("home X must not move from a keyguard slider", 0, latest.iosV3HomeX)
    }

    // R30 fix 4: the composition's `settings` parameter can stay a frame behind (the emulator's app
    // wrote home_scale 100 back from a keyguard edit). The preview keeps an optimistic local copy, so
    // the later keyguard edit must merge onto the earlier home scale instead of rewriting it.
    @Test
    fun `a keyguard x edit keeps the home scale from an earlier edit with a stale settings parameter`() {
        val stale = DuoSettings(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE, iosV3HomeScale = 100)
        var latest: DuoSettings? = null
        compose.setContent {
            CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                IosV3LivePreviewScreen(
                    settings = stale,
                    onUpdate = { latest = it },
                    onBack = {},
                    moduleDump = ""
                )
            }
        }

        // Simple mode has X (0), Y (1) and Block size (2). Set home scale first.
        val homeScale = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[2]
        homeScale.performScrollTo()
        homeScale.performTouchInput {
            click(Offset(width * 0.75f, height / 2f))
        }
        compose.waitForIdle()
        val homeScaleAfter = latest!!.iosV3HomeScale
        assertNotEquals("sanity: the home scale moved", 100, homeScaleAfter)

        // The parent settings never change (stale parameter); switch surface and edit keyguard X.
        compose.onNodeWithText("Lock screen").performScrollTo().performClick()
        compose.waitForIdle()
        val keyguardX = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[0]
        keyguardX.performScrollTo()
        keyguardX.performTouchInput {
            click(Offset(width * 0.75f, height / 2f))
        }
        compose.waitForIdle()

        assertEquals(
            "the keyguard edit must not rewrite the earlier home scale",
            homeScaleAfter,
            latest!!.iosV3HomeScale
        )
        assertNotEquals("the keyguard X edit lands", 0, latest!!.iosV3KeyguardX)
    }

    // R30 addendum 1: an external `settings` emission that predates a local edit must never replace
    // the optimistic value. [DuoSettings] has no revision field, so the parent's parameter value is
    // the ordering signal: the older emission keeps home at 100, the parent echo equals the local
    // edit, and a value after that echo is a genuinely newer external revision.
    @Test
    fun `a stale external emission after a local edit cannot snap the preview back`() {
        var external by mutableStateOf(
            DuoSettings(
                iosV3Mode = DuoPrefs.IOS_V3_SIMPLE,
                iosV3HomeScale = 100,
                edgePadding = 100
            )
        )
        var latest: DuoSettings? = null
        compose.setContent {
            CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                IosV3LivePreviewScreen(
                    settings = external,
                    // Deliberately does not update `external`: this models a parent that is still on
                    // the previous revision while the local edit is being pushed.
                    onUpdate = { latest = it },
                    onBack = {},
                    moduleDump = ""
                )
            }
        }

        // Simple mode has X (0), Y (1) and Block size (2). Edit home scale through the real slider.
        val homeScale = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))[2]
        homeScale.performScrollTo()
        homeScale.performTouchInput {
            click(Offset(width * 2f / 3f, height / 2f))
        }
        compose.waitForIdle()
        val localScale = latest!!.iosV3HomeScale
        assertNotEquals("sanity: the home scale moved", 100, localScale)
        compose.onNodeWithText("Block size: $localScale%").assertExists()

        // A late emission from the previous revision: home is still 100.
        compose.runOnIdle { external = external.copy(edgePadding = 40) }
        compose.waitForIdle()

        assertEquals(
            "a stale external emission must not overwrite the last local edit",
            localScale,
            latest!!.iosV3HomeScale
        )
        compose.onNodeWithText("Block size: $localScale%").assertExists()
        assertTrue(
            "the preview must keep the local scale instead of the stale 100",
            compose.onAllNodesWithText("Block size: 100%").fetchSemanticsNodes().isEmpty()
        )

        // The parent echoes the local edit; the guard is released.
        compose.runOnIdle { external = latest!! }
        compose.waitForIdle()
        compose.onNodeWithText("Block size: $localScale%").assertExists()

        // A genuinely newer external revision is adopted, so the guard is not a permanent freeze.
        compose.runOnIdle { external = latest!!.copy(iosV3HomeScale = 120, edgePadding = 60) }
        compose.waitForIdle()
        compose.onNodeWithText("Block size: 120%").assertExists()
    }
}
