package io.github.kvmy666.duostatusbar.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The "Open live preview" control is the primary action of the iOS card, so it must read as a primary
 * fill (the app's wine with a white label), not as a neutral outline. The colour check reads the
 * rendered pixels of the real [IosModeSection], not the source.
 *
 * The preview pane inside the card loops on a 2200 ms delay; `mainClock.autoAdvance` is paused before
 * the first composition so Robolectric never spins on it (the [ConsentDialogTest] pattern).
 *
 * The test needs only the Material Button pixels, so it deliberately provides no glass backdrop: the
 * section's fallbacks (GlassSwitch to Material Switch, GlassCard to Card) are the supported
 * no-backdrop path and leave the Button unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosOpenPreviewButtonTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val wine = Color(0xFF7B1E3A)

    private fun renderSection(settings: DuoSettings, onOpenPreview: (() -> Unit)?) {
        // Stop the clock before the first composition so IosPreviewPane's infinite loop stays parked.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DuoTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp)
                    ) {
                        IosModeSection(
                            settings = settings,
                            onUpdate = {},
                            matches = SearchGate { true },
                            iosAvailable = true,
                            onOpenPreview = onOpenPreview
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `the open live preview button is filled wine with a white label and keeps its click`() {
        var clicks = 0
        renderSection(
            settings = DuoSettings(enabled = true, iosMode = true),
            onOpenPreview = { clicks++ }
        )

        val label = compose.activity.getString(R.string.settings_ios_v3_open_preview)
        val button = compose.onNodeWithText(label)
        button.performScrollTo()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        button.assertIsDisplayed()
        button.assertIsEnabled()

        val image = captureNode(button)
        val stats = image.stats()
        val opaque = image.pixels().filter { it.alpha >= 0.99f }
        val opaqueNearWhite = opaque.count { it.isNearWhite() }
        val opaqueWhite = opaque.count { it.isWhite() }
        // Brightest fully opaque pixel by its dimmest channel: pure white must survive the crop.
        val brightest = opaque.maxByOrNull { it.dimmestChannel() }
        println("ios_open_preview pixels: dominant=${stats.dominant.asHex()} " +
            "share=${"%.1f".format(stats.dominantShareOfAll * 100)}% " +
            "opaque=${stats.opaqueCount} nearWhite=$opaqueNearWhite white=$opaqueWhite " +
            "brightest=${brightest?.asHex()}")

        assertTrue(
            "button fill ${stats.dominant.asHex()} is not within 8 per channel of wine " +
                "${wine.asHex()} ($stats)",
            stats.dominant.isNear(wine)
        )
        assertTrue(
            "the wine fill only covers ${"%.1f".format(stats.dominantShareOfAll * 100)}% of the " +
                "button, so it is not a fill ($stats)",
            stats.dominantShareOfAll >= 0.30
        )
        assertTrue(
            "the label has only $opaqueWhite fully opaque white (>= 250 per channel) pixels, " +
                "so the label is not actually white",
            opaqueWhite >= 100
        )
        assertTrue(
            "the brightest fully opaque pixel is ${brightest?.asHex() ?: "missing"}, not within " +
                "5 per channel of pure white, so the label is not white",
            brightest != null && brightest.isWhite()
        )

        button.performClick()
        assertEquals("the button click did not reach onOpenPreview", 1, clicks)
    }

    @Test
    fun `the button follows the existing enabled rule`() {
        renderSection(
            settings = DuoSettings(enabled = true, iosMode = false),
            onOpenPreview = {}
        )

        val label = compose.activity.getString(R.string.settings_ios_v3_open_preview)
        val button = compose.onNodeWithText(label)
        button.performScrollTo()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        // The existing rule is `tuning && onOpenPreview != null`; with iOS off it stays disabled.
        button.assertIsNotEnabled()
    }

    @Test
    fun `the button is disabled when there is no preview callback`() {
        renderSection(
            settings = DuoSettings(enabled = true, iosMode = true),
            onOpenPreview = null
        )

        val label = compose.activity.getString(R.string.settings_ios_v3_open_preview)
        val button = compose.onNodeWithText(label)
        button.performScrollTo()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        // The existing rule is `tuning && onOpenPreview != null`; the null callback disables it.
        button.assertIsNotEnabled()
    }

    /**
     * Robolectric cannot always service the window-capture redraw that [captureToImage] waits for, so
     * the fallback draws the activity's real Compose host view into a bitmap and crops the node's
     * bounds. The pixels are the same composition the phone renders; only the copy mechanism differs.
     */
    private fun captureNode(node: SemanticsNodeInteraction): ImageBitmap {
        return try {
            node.captureToImage()
        } catch (timeout: ComposeTimeoutException) {
            renderNodeFromActivity(node)
        } catch (unsupported: UnsupportedOperationException) {
            renderNodeFromActivity(node)
        }
    }

    private fun renderNodeFromActivity(node: SemanticsNodeInteraction): ImageBitmap {
        val semantics = node.fetchSemanticsNode()
        val host = findComposeHost(compose.activity.window.decorView)
            ?: error("the composition has no Compose host view")
        if (host.width == 0 || host.height == 0) {
            val dm = host.resources.displayMetrics
            host.measure(
                View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
            )
            host.layout(0, 0, host.measuredWidth, host.measuredHeight)
        }

        val full = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(full))

        val bounds = semantics.boundsInRoot
        val left = kotlin.math.floor(bounds.left.toDouble()).toInt().coerceIn(0, full.width - 1)
        val top = kotlin.math.floor(bounds.top.toDouble()).toInt().coerceIn(0, full.height - 1)
        val right = kotlin.math.ceil(bounds.right.toDouble()).toInt().coerceIn(left + 1, full.width)
        val bottom = kotlin.math.ceil(bounds.bottom.toDouble()).toInt().coerceIn(top + 1, full.height)
        return Bitmap.createBitmap(full, left, top, right - left, bottom - top).asImageBitmap()
    }

    private fun findComposeHost(view: View): View? = when (view) {
        is AbstractComposeView -> view
        is ViewGroup -> (0 until view.childCount)
            .asSequence()
            .mapNotNull { findComposeHost(view.getChildAt(it)) }
            .firstOrNull()
        else -> null
    }

    private fun Color.channel(component: Float): Int = (component * 255f).roundToInt()

    private fun Color.isNear(other: Color, tolerance: Int = 8): Boolean =
        abs(channel(red) - other.channel(other.red)) <= tolerance &&
            abs(channel(green) - other.channel(other.green)) <= tolerance &&
            abs(channel(blue) - other.channel(other.blue)) <= tolerance

    private fun Color.isNearWhite(): Boolean =
        channel(red) >= 240 && channel(green) >= 240 && channel(blue) >= 240

    /** Pure white within 5 per channel: the label must render as white, not merely near-white. */
    private fun Color.isWhite(): Boolean =
        channel(red) >= 250 && channel(green) >= 250 && channel(blue) >= 250

    private fun Color.dimmestChannel(): Int =
        minOf(channel(red), channel(green), channel(blue))

    private fun Color.asHex(): String =
        "#%02X%02X%02X".format(channel(red), channel(green), channel(blue))

    private fun ImageBitmap.pixels(): List<Color> {
        val map = toPixelMap()
        return buildList(map.width * map.height) {
            for (y in 0 until map.height) for (x in 0 until map.width) add(map[x, y])
        }
    }

    private data class PixelStats(
        val dominant: Color,
        val dominantCount: Int,
        val opaqueCount: Int,
        val total: Int
    ) {
        val dominantShareOfAll: Double get() = dominantCount.toDouble() / total
    }

    /** Most frequent fully opaque pixel, ignoring white (and near-white) label glyphs. */
    private fun ImageBitmap.stats(): PixelStats {
        val all = pixels()
        val counts = HashMap<Int, Int>()
        var best = 0
        var bestCount = 0
        var opaque = 0
        all.forEach { color ->
            if (color.alpha >= 0.99f) opaque++
            if (color.alpha < 0.99f || color.isNearWhite()) return@forEach
            val packed = (color.channel(color.red) shl 16) or
                (color.channel(color.green) shl 8) or
                color.channel(color.blue)
            val count = (counts[packed] ?: 0) + 1
            counts[packed] = count
            if (count > bestCount) {
                bestCount = count
                best = packed
            }
        }
        assertTrue("the captured region contains no opaque coloured pixels", bestCount > 0)
        return PixelStats(Color(0xFF000000L or best.toLong()), bestCount, opaque, all.size)
    }
}
