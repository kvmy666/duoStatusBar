package io.github.kvmy666.duostatusbar.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Compose semantics for the liquid slider. It never asserts pixels: the glasses are shaders, and a
 * screenshot would make this test GPU- and version-dependent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class LiquidGlassSliderUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `content description, progress and SetProgress are exposed over a live backdrop`() {
        val value = mutableFloatStateOf(0.2f)
        compose.setContent {
            WithLiveBackdrop {
                LiquidGlassSlider(
                    value = value.floatValue,
                    range = 0f..1f,
                    steps = 0,
                    enabled = true,
                    contentDescription = "Battery",
                    onValueChange = { value.floatValue = it }
                )
            }
        }

        val node = compose.onNodeWithContentDescription("Battery")
        node.assertExists()
        val semantics = node.fetchSemanticsNode().config
        assertTrue(semantics.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertTrue(semantics.contains(SemanticsActions.SetProgress))

        node.performSemanticsAction(SemanticsActions.SetProgress) { set -> set(0.75f) }
        compose.runOnIdle { assertEquals(0.75f, value.floatValue, 0.001f) }
    }

    @Test
    fun `disabled slider exposes no SetProgress action`() {
        compose.setContent {
            WithLiveBackdrop {
                LiquidGlassSlider(
                    value = 0.4f,
                    range = 0f..1f,
                    enabled = false,
                    contentDescription = "Battery",
                    onValueChange = {}
                )
            }
        }

        val semantics = compose.onNodeWithContentDescription("Battery").fetchSemanticsNode().config
        assertTrue(semantics.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertFalse(semantics.contains(SemanticsActions.SetProgress))
        assertTrue(semantics.contains(SemanticsProperties.Disabled))
    }

    @Test
    fun `material fallback keeps the content description and SetProgress`() {
        compose.setContent {
            DuoTheme {
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    LiquidGlassSlider(
                        value = 0.3f,
                        range = 0f..1f,
                        contentDescription = "Battery",
                        onValueChange = {}
                    )
                }
            }
        }

        val node = compose.onNodeWithContentDescription("Battery")
        node.assertExists()
        val semantics = node.fetchSemanticsNode().config
        assertTrue(semantics.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertTrue(semantics.contains(SemanticsActions.SetProgress))
    }

    @Composable
    private fun WithLiveBackdrop(content: @Composable () -> Unit) {
        val backdrop = rememberLayerBackdrop()
        DuoTheme {
            CompositionLocalProvider(LocalGlassBackdrop provides backdrop) {
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    Box(Modifier.fillMaxWidth()) { content() }
                }
            }
        }
    }
}
