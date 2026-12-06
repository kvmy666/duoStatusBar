package io.github.kvmy666.duostatusbar.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F4: the drawing card must show the module's real renderer. With the setting on Animated but the P2
 * runtime drawing Canvas, the card says so (with the status reason) and never claims "Using Animated".
 * A selection is live, so any of the three options shows the short "no restart" confirmation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class EngineCardUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val canvasStatus = "process=com.android.systemui pid=10747 · owner=duo · stage=2 " +
        "· renderer=Canvas · attached=true · size=135% · offset=0dp · split=false · lock=false " +
        "· icons=0dp · edge=100% · percent=true · rev=18087 · riveAttempts=0 " +
        "· rendererReason=p2_no_rive · hookCode=151"

    private fun pump(frames: Int = 2) {
        repeat(frames) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    @Test
    fun `a Rive setting drawing Canvas shows the truth, not Using Animated`() {
        compose.setContent {
            DuoTheme(dark = true) {
                EngineCard(
                    settings = DuoSettings(engineMode = DuoPrefs.ENGINE_RIVE),
                    enabled = true,
                    fallback = "",
                    onEngineSelected = {},
                    statusReader = { canvasStatus }
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Animated is drawing with Canvas: p2_no_rive").assertExists()
        compose.onNodeWithText("Using Animated").assertDoesNotExist()
    }

    @Test
    fun `selecting an option confirms it is applied without a restart`() {
        // Pause the clock so the 4 s confirmation cannot expire inside the assertion window.
        compose.mainClock.autoAdvance = false
        var selected: String? = null
        compose.setContent {
            DuoTheme(dark = true) {
                EngineCard(
                    settings = DuoSettings(engineMode = DuoPrefs.ENGINE_RIVE),
                    enabled = true,
                    fallback = "",
                    onEngineSelected = { selected = it },
                    statusReader = { canvasStatus },
                    appliedVisibleMs = 60_000L
                )
            }
        }
        pump()

        // Open the picker (its button shows the selected label), then pick Compatible.
        compose.onNodeWithText("Animated").performClick()
        pump()
        compose.onNodeWithText("Compatible").performClick()
        pump()

        assertEquals(DuoPrefs.ENGINE_CANVAS, selected)
        compose.onNodeWithText("Applied. No restart needed.").assertExists()
    }
}
