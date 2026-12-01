package io.github.kvmy666.duostatusbar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import org.junit.Assert.assertEquals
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

        // OptionPicker shows the current choice; open it and pick Advanced.
        compose.onNodeWithText("Simple").performClick()
        compose.onNodeWithText("Advanced").performClick()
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
}
