package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Size-source chain (brainstorm Q5, design §8, contract R29-L1 task A).
 *
 * Order is fixed: measured stock icon -> `android:status_bar_icon_size` -> bar height x `44.4/63`
 * (evidence `hook/IosSlotLayout.kt:61,71,193` at 1272 px) -> host clock cap x `1.08`
 * (evidence `hook/IosSlotLayout.kt:78`). Any non-finite/non-positive input is rejected, and the
 * caller rounds. The resolver owns the Android reads; the chain stays pure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosSizeSourceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `stock icon wins over every other source`() {
        val size = IosV3SizeChain.resolve(24, 30f, 63, 28f)
        assertEquals(IosV3SizeSource.STOCK_ICON, size.source)
        assertEquals(24f, size.px, 0f)
        assertTrue(size.detail.contains("24"))
    }

    @Test
    fun `status bar icon size is the second source`() {
        val size = IosV3SizeChain.resolve(null, 30f, 63, 28f)
        assertEquals(IosV3SizeSource.STATUS_BAR_ICON_SIZE, size.source)
        assertEquals(30f, size.px, 0f)
    }

    @Test
    fun `bar height ratio is exactly 44_4 over 63`() {
        val size = IosV3SizeChain.resolve(null, null, 63, 28f)
        assertEquals(IosV3SizeSource.BAR_HEIGHT_RATIO, size.source)
        assertEquals(44.4f, size.px, 0.001f)
    }

    @Test
    fun `bar height ratio scales with the bar`() {
        val size = IosV3SizeChain.resolve(null, null, 126, null)
        assertEquals(126f * 44.4f / 63f, size.px, 0.001f)
    }

    @Test
    fun `clock cap is multiplied by 1_08`() {
        val size = IosV3SizeChain.resolve(null, null, null, 28f)
        assertEquals(IosV3SizeSource.CLOCK, size.source)
        assertEquals(30.24f, size.px, 0.001f)
    }

    @Test
    fun `no input is NONE`() {
        val size = IosV3SizeChain.resolve(null, null, null, null)
        assertEquals(IosV3SizeSource.NONE, size.source)
        assertEquals(0f, size.px, 0f)
    }

    @Test
    fun `zero negative NaN and infinite inputs are rejected`() {
        assertEquals(
            IosV3SizeSource.STATUS_BAR_ICON_SIZE,
            IosV3SizeChain.resolve(0, 24f, null, null).source
        )
        assertEquals(
            IosV3SizeSource.STATUS_BAR_ICON_SIZE,
            IosV3SizeChain.resolve(-5, 24f, null, null).source
        )
        assertEquals(
            IosV3SizeSource.BAR_HEIGHT_RATIO,
            IosV3SizeChain.resolve(null, Float.NaN, 63, null).source
        )
        assertEquals(
            IosV3SizeSource.BAR_HEIGHT_RATIO,
            IosV3SizeChain.resolve(null, Float.POSITIVE_INFINITY, 63, null).source
        )
        assertEquals(
            IosV3SizeSource.BAR_HEIGHT_RATIO,
            IosV3SizeChain.resolve(null, -1f, 63, null).source
        )
        assertEquals(
            IosV3SizeSource.NONE,
            IosV3SizeChain.resolve(null, null, null, Float.NaN).source
        )
        assertEquals(
            IosV3SizeSource.NONE,
            IosV3SizeChain.resolve(null, null, 0, -1f).source
        )
    }

    @Test
    fun `detail stays bounded`() {
        val size = IosV3SizeChain.resolve(null, 30f, null, null)
        assertTrue(size.detail.length <= 64)
    }

    @Test
    fun `resolver reads the stock height through the callback`() {
        val resolver = IosV3SizeResolver("com.android.systemui") { 26 }
        val size = resolver.resolve(context, null, null)
        assertEquals(IosV3SizeSource.STOCK_ICON, size.source)
        assertEquals(26f, size.px, 0f)
    }

    @Test
    fun `resolver reads status_bar_icon_size through its dimension seam`() {
        val resolver = IosV3SizeResolver("com.android.systemui") { null }
        resolver.dimensionPxOverride = { 42f }
        val size = resolver.resolve(context, null, null)
        assertEquals(IosV3SizeSource.STATUS_BAR_ICON_SIZE, size.source)
        assertEquals(42f, size.px, 0f)
    }

    @Test
    fun `resolver falls to the bar height when the root has one`() {
        val resolver = IosV3SizeResolver("com.android.systemui") { null }
        resolver.dimensionPxOverride = { null }
        val root = View(context)
        root.layout(0, 0, 100, 63)
        val size = resolver.resolve(context, root, null)
        assertEquals(IosV3SizeSource.BAR_HEIGHT_RATIO, size.source)
        assertEquals(44.4f, size.px, 0.001f)
    }

    @Test
    fun `resolver reads the clock cap locally`() {
        val resolver = IosV3SizeResolver("com.android.systemui") { null }
        resolver.dimensionPxOverride = { null }
        val clock = TextView(context).apply {
            textSize = 20f
            text = "10:00"
        }
        val size = resolver.resolve(context, null, clock)
        assertEquals(IosV3SizeSource.CLOCK, size.source)
        assertTrue(size.px > 0f)
    }

    @Test
    fun `log key is stable per source and surface`() {
        val a = IosV3SizeResolver.logKey(IosV3SizeSource.STOCK_ICON, "home")
        val b = IosV3SizeResolver.logKey(IosV3SizeSource.STOCK_ICON, "home")
        val c = IosV3SizeResolver.logKey(IosV3SizeSource.STOCK_ICON, "shade")
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun `size source has no android util log and no polling`() {
        val text = read("app/src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosSizeSource.kt")
        assertFalse(text.contains("android.util.Log"))
        assertFalse(text.contains("postDelayed"))
        assertFalse(text.contains("Choreographer"))
    }

    private fun read(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.exists()) return candidate.readText(Charsets.UTF_8)
            dir = dir.parentFile
        }
        throw AssertionError("$relative not found")
    }
}
