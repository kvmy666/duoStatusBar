package io.github.kvmy666.duostatusbar.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import io.github.kvmy666.duostatusbar.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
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
 * The light scheme is not shipped (the app is dark by design), but it must stay readable so a future
 * opt-in or the Robolectric stress screenshots do not show white ink on a porcelain page. The dark
 * scheme's text tokens are the same colours the old fixed constants used, so its pixels must not move.
 *
 * The pixel half renders the real [HomeTitleText] composable from DuoHomeScreen, not a copy. The pure
 * half reads the two Material schemes directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LightThemeContrastTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `the light title is dark ink on the porcelain background`() {
        val ink = renderTitle(dark = false)
        println(
            "R33 light title pixels: ink=${ink.darkest.asHex()} min=${ink.minLuminance} " +
                "background=${ink.brightest.asHex()} max=${ink.maxLuminance}"
        )

        assertTrue(
            "light title darkest pixel luminance ${ink.minLuminance} is not dark ink",
            ink.minLuminance < 0.05f
        )
        assertTrue(
            "light page background luminance ${ink.maxLuminance} is not a light surface",
            ink.maxLuminance > 0.80f
        )
        assertTrue(
            "light title ink ${ink.darkest.asHex()} does not match the porcelain onBackground token",
            ink.darkest.isNear(PorcelainWine.onBackground)
        )
    }

    @Test
    fun `the dark title keeps the pre-existing near-white ink`() {
        val ink = renderTitle(dark = true)
        println(
            "R33 dark title pixels: background=${ink.darkest.asHex()} min=${ink.minLuminance} " +
                "ink=${ink.brightest.asHex()} max=${ink.maxLuminance}"
        )

        assertTrue(
            "dark title brightest pixel luminance ${ink.maxLuminance} is not light ink",
            ink.maxLuminance > 0.70f
        )
        assertTrue(
            "dark title ink ${ink.brightest.asHex()} is not the unchanged TextPrimary colour",
            ink.brightest.isNear(DuoColors.TextPrimary)
        )
        // The darkest pixel is the dark page behind the glyphs; the title did not become a light card.
        assertTrue(
            "dark page background luminance ${ink.minLuminance} is not dark",
            ink.minLuminance < 0.02f
        )
    }

    @Test
    fun `both schemes meet the WCAG AA contrast ratio on theme text pairs`() {
        assertContrast("light onBackground/background", PorcelainWine.onBackground, PorcelainWine.background)
        assertContrast("light onSurfaceVariant/surface", PorcelainWine.onSurfaceVariant, PorcelainWine.surface)
        assertContrast("dark onBackground/background", ObsidianWine.onBackground, ObsidianWine.background)
        assertContrast("dark onSurfaceVariant/surface", ObsidianWine.onSurfaceVariant, ObsidianWine.surface)
    }

    @Test
    fun `the dark scheme tokens are still the old fixed colours`() {
        assertEquals(DuoColors.Background, ObsidianWine.background)
        assertEquals(DuoColors.TextPrimary, ObsidianWine.onBackground)
        assertEquals(DuoColors.TextPrimary, ObsidianWine.onSurface)
        assertEquals(DuoColors.Surface, ObsidianWine.surfaceVariant)
        assertEquals(DuoColors.TextSecondary, ObsidianWine.onSurfaceVariant)
    }

    private fun assertContrast(label: String, foreground: Color, background: Color) {
        val ratio = contrastRatio(foreground, background)
        assertTrue("$label contrast $ratio is below WCAG AA 4.5", ratio >= 4.5f)
    }

    private fun contrastRatio(a: Color, b: Color): Float {
        val la = a.luminance()
        val lb = b.luminance()
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    /**
     * Renders the production title on the production theme background and samples the title node's
     * pixels. The decor/host draw is used instead of `captureToImage` because Robolectric can not
     * always service that window copy; the pixels still come from the real composition.
     */
    private fun renderTitle(dark: Boolean): Ink {
        val title = compose.activity.getString(R.string.app_name)
        compose.setContent {
            DuoTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    HomeTitleText(Modifier.padding(horizontal = 20.dp, vertical = 24.dp))
                }
            }
        }
        compose.waitForIdle()

        val node = compose.onNodeWithText(title).fetchSemanticsNode()
        val host = findComposeHost(compose.activity.window.decorView)
            ?: error("the title composition has no Compose host view")
        if (host.width <= 0 || host.height <= 0) {
            val dm = host.resources.displayMetrics
            host.measure(
                View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
            )
            host.layout(0, 0, host.measuredWidth, host.measuredHeight)
        }

        val full = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(full))

        val bounds = node.boundsInRoot
        val left = bounds.left.toInt().coerceIn(0, full.width - 1)
        val top = bounds.top.toInt().coerceIn(0, full.height - 1)
        val right = bounds.right.roundToInt().coerceIn(left + 1, full.width)
        val bottom = bounds.bottom.roundToInt().coerceIn(top + 1, full.height)

        var darkest: Color? = null
        var brightest: Color? = null
        var minLuminance = Float.MAX_VALUE
        var maxLuminance = -1f
        for (y in top until bottom) {
            for (x in left until right) {
                val pixel = full.getPixel(x, y)
                if ((pixel ushr 24) < 0xF0) continue
                val color = Color(pixel)
                val luminance = color.luminance()
                if (luminance < minLuminance) {
                    minLuminance = luminance
                    darkest = color
                }
                if (luminance > maxLuminance) {
                    maxLuminance = luminance
                    brightest = color
                }
            }
        }
        assertTrue("the title crop contains no opaque pixels", maxLuminance >= 0f)
        return Ink(
            darkest = darkest ?: error("no darkest pixel"),
            brightest = brightest ?: error("no brightest pixel"),
            minLuminance = minLuminance,
            maxLuminance = maxLuminance
        )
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

    private fun Color.asHex(): String =
        "#%02X%02X%02X".format(channel(red), channel(green), channel(blue))

    private data class Ink(
        val darkest: Color,
        val brightest: Color,
        val minLuminance: Float,
        val maxLuminance: Float
    )
}
