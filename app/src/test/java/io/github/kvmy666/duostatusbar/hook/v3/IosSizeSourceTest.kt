package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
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
 * Order is fixed: the drawn stock Wi-Fi/mobile ink -> `android:status_bar_icon_size` -> bar height x
 * `44.4/63` (evidence `hook/IosSlotLayout.kt:61,71,193` at 1272 px) -> host clock cap x `1.08`
 * (evidence `hook/IosSlotLayout.kt:78`). Any non-finite/non-positive input is rejected, and the
 * caller rounds. The resolver owns the Android reads; the chain stays pure.
 *
 * R30 fix 3 evidence: the owner's phone logs `v3 size: source=STOCK_ICON px=63.0 surface=home` and
 * `surface=keyguard` (`phone-v3b/m.txt:397,:403`) while the stock Wi-Fi/mobile drawn ink is ~35 px and
 * equals V2's size; the 63 is the stock icon *box* (`sysui-dump.txt:37386` battery box, `:37346`
 * wifi_signal, `:37362` mobile_signal). The size must come from the ink, not the box.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosSizeSourceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `size uses 35px stock ink not 63px battery box`() {
        val size = IosV3SizeChain.resolve(35, 63, null, null, null)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(35f, size.px, 0f)
        assertEquals(35, size.inkPx)
        assertEquals(63, size.boxPx)
        assertTrue(size.detail, size.detail.contains("stock-ink 35px box 63px"))
        val line = IosV3SizeChain.line(size, "home")
        assertEquals(
            "v3 size: source=STOCK_INK inkPx=35 boxPx=63 surface=home",
            line
        )
        assertTrue(line, line.contains("inkPx=35"))
        assertTrue(line, line.contains("boxPx=63"))
    }

    @Test
    fun `stock ink wins over every other source`() {
        val size = IosV3SizeChain.resolve(24, 63, 30f, 63, 28f)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(24f, size.px, 0f)
        assertTrue(size.detail.contains("24"))
    }

    @Test
    fun `status bar icon size is the second source`() {
        val size = IosV3SizeChain.resolve(null, 63, 30f, 63, 28f)
        assertEquals(IosV3SizeSource.STATUS_BAR_ICON_SIZE, size.source)
        assertEquals(30f, size.px, 0f)
        assertEquals(30, size.inkPx)
        assertEquals(63, size.boxPx)
    }

    @Test
    fun `bar height ratio is exactly 44_4 over 63`() {
        val size = IosV3SizeChain.resolve(null, null, null, 63, 28f)
        assertEquals(IosV3SizeSource.BAR_HEIGHT_RATIO, size.source)
        assertEquals(44.4f, size.px, 0.001f)
    }

    @Test
    fun `bar height ratio scales with the bar`() {
        val size = IosV3SizeChain.resolve(null, null, null, 126, null)
        assertEquals(126f * 44.4f / 63f, size.px, 0.001f)
    }

    @Test
    fun `clock cap is multiplied by 1_08`() {
        val size = IosV3SizeChain.resolve(null, null, null, null, 28f)
        assertEquals(IosV3SizeSource.CLOCK, size.source)
        assertEquals(30.24f, size.px, 0.001f)
    }

    @Test
    fun `no input is NONE`() {
        val size = IosV3SizeChain.resolve(null, null, null, null, null)
        assertEquals(IosV3SizeSource.NONE, size.source)
        assertEquals(0f, size.px, 0f)
        assertEquals("v3 size: source=NONE inkPx=0 boxPx=0 surface=home", IosV3SizeChain.line(size, "home"))
    }

    @Test
    fun `zero negative NaN and infinite inputs are rejected`() {
        assertEquals(
            IosV3SizeSource.STATUS_BAR_ICON_SIZE,
            IosV3SizeChain.resolve(0, 63, 24f, null, null).source
        )
        assertEquals(
            IosV3SizeSource.STATUS_BAR_ICON_SIZE,
            IosV3SizeChain.resolve(-5, 63, 24f, null, null).source
        )
        assertEquals(
            IosV3SizeSource.BAR_HEIGHT_RATIO,
            IosV3SizeChain.resolve(null, null, Float.NaN, 63, null).source
        )
        assertEquals(
            IosV3SizeSource.BAR_HEIGHT_RATIO,
            IosV3SizeChain.resolve(null, null, Float.POSITIVE_INFINITY, 63, null).source
        )
        assertEquals(
            IosV3SizeSource.BAR_HEIGHT_RATIO,
            IosV3SizeChain.resolve(null, null, -1f, 63, null).source
        )
        assertEquals(
            IosV3SizeSource.NONE,
            IosV3SizeChain.resolve(null, null, null, null, Float.NaN).source
        )
        assertEquals(
            IosV3SizeSource.NONE,
            IosV3SizeChain.resolve(null, null, null, 0, -1f).source
        )
    }

    @Test
    fun `detail stays bounded`() {
        val size = IosV3SizeChain.resolve(null, null, 30f, null, null)
        assertTrue(size.detail.length <= 64)
    }

    @Test
    fun `resolver reads the stock ink and box through its providers`() {
        val resolver = IosV3SizeResolver("com.android.systemui", { 35 }, { 63 })
        val size = resolver.resolve(context, null, null)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(35f, size.px, 0f)
        assertEquals(63, size.boxPx)
    }

    @Test
    fun `resolver reads status_bar_icon_size through its dimension seam`() {
        val resolver = IosV3SizeResolver("com.android.systemui", { null }, { 63 })
        resolver.dimensionPxOverride = { 42f }
        val size = resolver.resolve(context, null, null)
        assertEquals(IosV3SizeSource.STATUS_BAR_ICON_SIZE, size.source)
        assertEquals(42f, size.px, 0f)
        assertEquals(42, size.inkPx)
        assertEquals(63, size.boxPx)
    }

    @Test
    fun `resolver falls to the bar height when the root has one`() {
        val resolver = IosV3SizeResolver("com.android.systemui", { null }, { 0 })
        resolver.dimensionPxOverride = { null }
        val root = View(context)
        root.layout(0, 0, 100, 63)
        val size = resolver.resolve(context, root, null)
        assertEquals(IosV3SizeSource.BAR_HEIGHT_RATIO, size.source)
        assertEquals(44.4f, size.px, 0.001f)
    }

    @Test
    fun `resolver reads the clock cap locally`() {
        val resolver = IosV3SizeResolver("com.android.systemui", { null }, { 0 })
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
    fun `log key is stable per source surface ink and box`() {
        val a = IosV3SizeResolver.logKey(
            IosV3Size(IosV3SizeSource.STOCK_INK, 35f, "", 35, 63),
            "home"
        )
        val b = IosV3SizeResolver.logKey(
            IosV3Size(IosV3SizeSource.STOCK_INK, 35f, "", 35, 63),
            "home"
        )
        val c = IosV3SizeResolver.logKey(
            IosV3Size(IosV3SizeSource.STOCK_INK, 35f, "", 35, 63),
            "shade"
        )
        val d = IosV3SizeResolver.logKey(
            IosV3Size(IosV3SizeSource.STOCK_INK, 35f, "", 35, 53),
            "home"
        )
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertNotEquals(a, d)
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

/** A leaf whose simple name carries the `wifi`/`wifiview` shape token so the router sees it. */
private class FakeWifiView(context: Context) : FrameLayout(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        // A real laid-out leaf sizes its icon; keep the fake child at the leaf size without a measure pass.
        getChildAt(0)?.layout(0, 0, r - l, b - t)
    }
}

/**
 * R30 fix 3: the ink is measured from the drawable's drawn alpha, not read off the stock icon box.
 *
 * Evidence: `phone-v3b/sysui-dump.txt:37346` wifi_signal box is `3,0-73,51` and `:37362` mobile_signal
 * is `0,6-60,57`, while the brief says the owner's drawn stock ink is ~35 px (V2's size). The dump
 * cannot prove 35, so [IosV3Ink] rasterises the live drawable at runtime and scans alpha; this test
 * pins the scanner with a 10x35 opaque band inside a 20x63 box.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3InkTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `measures the drawn alpha band and restores drawable bounds`() {
        val bitmap = Bitmap.createBitmap(20, 63, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRect(5f, 14f, 15f, 49f, paint) // 35 opaque rows, transparent above/below.
        val drawable = BitmapDrawable(context.resources, bitmap)
        drawable.setBounds(1, 2, 11, 22)

        val image = ImageView(context).apply {
            setImageDrawable(drawable)
            layout(0, 0, 20, 63)
        }
        val leaf = FakeWifiView(context)
        leaf.addView(image)
        leaf.layout(0, 0, 20, 63)
        // The ImageView layout pass may own the drawable bounds; measure must restore exactly those.
        val before = Rect(drawable.bounds)

        val ink = IosV3Ink.measure(leaf, null)

        assertEquals(35, ink?.px)
        assertEquals(63, ink?.boxPx)
        assertEquals(before, Rect(drawable.bounds))
    }
}
