package io.github.kvmy666.duostatusbar.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.kvmy666.duostatusbar.DuoPreview
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pins the Home preview's Canvas fallback to the same `Fit.CONTAIN` contract the Rive path honours.
 *
 * In Robolectric the native Rive runtime does not load, so [DuoPreview] composes its fallback. The
 * tag `duo-preview-canvas` is on that fallback's [androidx.compose.ui.viewinterop.AndroidView]. Its
 * bounds must keep the 120:136 artboard aspect; the old full-width slot stretched the drawing, so in
 * the wide Home card the "78" and the arc spilled over the preview box.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoPreviewFallbackTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `canvas fallback keeps the artboard aspect ratio`() {
        compose.setContent {
            DuoTheme(dark = true) {
                Surface(Modifier.width(280.dp)) {
                    CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                        DuoPreview(pixelSize = 180)
                    }
                }
            }
        }
        compose.waitForIdle()

        val nodes = compose.onAllNodesWithTag("duo-preview-canvas").fetchSemanticsNodes()
        assertTrue(
            "expected the Canvas fallback AndroidView; it is absent, so either Rive ran in " +
                "Robolectric or the tag is not on that view",
            nodes.isNotEmpty()
        )
        for (node in nodes) {
            val bounds = node.boundsInRoot
            val ratio = bounds.width / bounds.height
            assertTrue(
                "Canvas fallback bounds ${bounds.width}x${bounds.height} have ratio $ratio, " +
                    "expected ${120f / 136f} (the 120:136 artboard, matching Rive Fit.CONTAIN)",
                abs(ratio - 120f / 136f) <= 0.01f
            )
        }
    }
}
