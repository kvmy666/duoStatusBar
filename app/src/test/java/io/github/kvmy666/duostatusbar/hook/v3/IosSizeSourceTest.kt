package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

/**
 * R31 fix 5: one size owner, no 70 px fallback.
 *
 * Only the measured stock Wi-Fi/mobile ink may produce a block size. The old
 * `status_bar_icon_size` / bar-height / clock ladder is gone from production resolution: with no ink
 * the chain returns NONE and the engine refuses to attach, so the stock icons stay whole.
 *
 * Phone evidence: `phone-v3c/m.txt:10570-10573` logged `source=STATUS_BAR_ICON_SIZE inkPx=70 boxPx=0`
 * on all four surfaces before measurement; later home was `inkPx=38 boxPx=63` (`:10712`) and QS
 * `inkPx=38 boxPx=56/101` (`:10735`, `:12004`). 70 px is the forbidden fallback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosSizeSourceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `38px stock ink with the 63 home box logs owner home`() {
        val size = IosV3SizeChain.resolve(38, 63, null, null, null)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(38f, size.px, 0f)
        assertEquals(38, size.inkPx)
        assertEquals(63, size.boxPx)
        val line = IosV3SizeChain.line(size, "home")
        assertEquals(
            "v3 size: owner=home source=STOCK_INK inkPx=38 boxPx=63 reusedBy=home surface=home",
            line
        )
    }

    @Test
    fun `38px stock ink with the QS boxes logs the QS line`() {
        val qs56 = IosV3SizeChain.line(IosV3SizeChain.resolve(38, 56, null, null, null), "qs")
        assertEquals(
            "v3 size: owner=qs source=STOCK_INK inkPx=38 boxPx=56 reusedBy=qs surface=qs",
            qs56
        )
        val qs101 = IosV3SizeChain.line(IosV3SizeChain.resolve(38, 101, null, null, null), "qs")
        assertEquals(
            "v3 size: owner=qs source=STOCK_INK inkPx=38 boxPx=101 reusedBy=qs surface=qs",
            qs101
        )
    }

    @Test
    fun `stock ink wins over every other input`() {
        val size = IosV3SizeChain.resolve(24, 63, 30f, 63, 28f)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(24f, size.px, 0f)
        assertTrue(size.detail.contains("24"))
    }

    // R38 item 2: with no measurable stock ink the row's own clock cap is the size source. The old
    // status-bar dimen and bar-height ladder stays ignored; only the clock cap may step in.
    @Test
    fun `missing stock ink uses the row clock cap`() {
        assertEquals(
            IosV3SizeSource.CLOCK,
            IosV3SizeChain.resolve(null, 63, 70f, 63, 28f).source
        )
        assertEquals(
            IosV3SizeSource.CLOCK,
            IosV3SizeChain.resolve(null, 63, 30f, 126, 28f).source
        )
        assertEquals(
            IosV3SizeSource.CLOCK,
            IosV3SizeChain.resolve(null, 63, null, null, 28f).source
        )
    }

    // R38 item 2 (RED): the measured stock ink is absent, so the row's clock cap is the owner.
    // 27 * 1.08 = 29.16 -> 29 whole pixels; boxPx is carried for the log only.
    @Test
    fun `stock ink absent uses the row clock cap`() {
        val size = IosV3SizeChain.resolve(null, 53, null, null, 27f)
        assertEquals(IosV3SizeSource.CLOCK, size.source)
        assertEquals(29, size.inkPx)
        assertEquals(29f, size.px, 0f)
        assertEquals(53, size.boxPx)
        assertTrue("the detail names the clock cap: ${size.detail}", size.detail.contains("27"))
    }

    // The measured stock ink always wins over the row clock cap.
    @Test
    fun `stock ink wins over the row clock cap`() {
        val size = IosV3SizeChain.resolve(33, 53, null, null, 27f)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(33, size.inkPx)
        assertEquals(33f, size.px, 0f)
    }

    // A zero or non-finite cap is not a size; the chain still refuses.
    @Test
    fun `zero and non finite clock cap is NONE`() {
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(null, 53, null, null, 0f).source)
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(null, 53, null, null, Float.NaN).source)
        assertEquals(
            IosV3SizeSource.NONE,
            IosV3SizeChain.resolve(null, 53, null, null, Float.POSITIVE_INFINITY).source
        )
    }

    @Test
    fun `zero negative and non finite ink is NONE`() {
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(0, 63, 70f, 63, null).source)
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(-5, 63, 70f, 63, null).source)
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(null, null, Float.NaN, 63, null).source)
        assertEquals(
            IosV3SizeSource.NONE,
            IosV3SizeChain.resolve(null, null, Float.POSITIVE_INFINITY, 63, null).source
        )
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(null, null, -1f, 63, null).source)
        assertEquals(IosV3SizeSource.NONE, IosV3SizeChain.resolve(null, null, null, 0, -1f).source)
    }

    @Test
    fun `no input is NONE`() {
        val size = IosV3SizeChain.resolve(null, null, null, null, null)
        assertEquals(IosV3SizeSource.NONE, size.source)
        assertEquals(0f, size.px, 0f)
        assertEquals(
            "v3 size: owner=- source=NONE inkPx=0 boxPx=0 reusedBy=- surface=home",
            IosV3SizeChain.line(size, "home")
        )
    }

    @Test
    fun `detail stays bounded`() {
        val size = IosV3SizeChain.resolve(38, null, null, null, null)
        assertTrue(size.detail.length <= 64)
    }

    @Test
    fun `resolver reads the stock ink and box through its providers`() {
        val resolver = IosV3SizeResolver("com.android.systemui", { 38 }, { 63 })
        val size = resolver.resolve(context, null, null)
        assertEquals(IosV3SizeSource.STOCK_INK, size.source)
        assertEquals(38f, size.px, 0f)
        assertEquals(63, size.boxPx)
    }

    @Test
    fun `resolver with no stock ink is NONE even when the status dimen exists`() {
        val resolver = IosV3SizeResolver("com.android.systemui", { null }, { 63 })
        val size = resolver.resolve(context, null, null)
        assertEquals(IosV3SizeSource.NONE, size.source)
    }

    // R38 item 2 wiring: the resolver reads the row clock's cap through [IosV3ClockCap] and the chain
    // turns it into `round(1.08 x cap)` ink; boxPx is carried from the stock box for the log only.
    @Test
    fun `resolver uses the row clock cap when no stock ink is measurable`() {
        val clock = TextView(context).apply { textSize = 27f }
        val cap = IosV3ClockCap.of(clock)
        assertNotNull("the clock cap is measurable", cap)
        val expected = (cap!! * 1.08f).roundToInt().coerceAtLeast(1)
        val size = IosV3SizeResolver("com.android.systemui", { null }, { 53 })
            .resolve(context, null, clock)
        assertEquals(IosV3SizeSource.CLOCK, size.source)
        assertEquals(expected, size.inkPx)
        assertEquals(expected.toFloat(), size.px, 0f)
        assertEquals(53, size.boxPx)
    }

    @Test
    fun `log key changes with owner and reused surface`() {
        val home = IosV3SizeResolver.logKey(
            IosV3Size(
                IosV3SizeSource.STOCK_INK,
                38f,
                "",
                38,
                63,
                ownerSurface = "home",
                reusedBy = "home"
            ),
            "keyguard"
        )
        val reused = IosV3SizeResolver.logKey(
            IosV3Size(
                IosV3SizeSource.STOCK_INK,
                38f,
                "",
                38,
                63,
                ownerSurface = "home",
                reusedBy = "keyguard"
            ),
            "keyguard"
        )
        assertNotEquals(home, reused)
    }

    @Test
    fun `size source has no android util log and no polling`() {
        val text = read("app/src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosSizeSource.kt")
        assertFalse(text.contains("android.util.Log"))
        assertFalse(text.contains("postDelayed"))
        assertFalse(text.contains("Choreographer"))
        assertFalse("the 70 px dimen read must be gone", text.contains("getIdentifier"))
        assertFalse("no dp->px fallback read", text.contains("getDimension"))
    }

    // R39-KG item 1: a clock-resolved size is shared when a surface measures neither ink nor a clock,
    // so the field keyguard (`owner=- source=NONE ... reason=size_none` on five users) reuses home.
    @Test
    fun `home clock is reused by keyguard keeping the exact home ink and line`() {
        val home = IosV3SizeShare.own(
            IosV3SizeChain.resolve(null, 0, null, null, 40f),
            IosV3Surface.HOME,
            "home"
        )
        assertEquals(IosV3SizeSource.CLOCK, home.source)
        assertEquals(43, home.inkPx)
        val owner = IosV3SizeShare.publishClock(null, home, IosV3Surface.HOME)
        assertNotNull(owner)
        assertEquals(home, owner)

        val reused = IosV3SizeShare.reuseClock(owner, "keyguard")
        assertNotNull(reused)
        assertEquals(IosV3SizeSource.CLOCK, reused!!.source)
        assertEquals(home.inkPx, reused.inkPx)
        assertEquals(home.px, reused.px, 0f)
        assertEquals(
            "v3 size: owner=home source=CLOCK inkPx=43 boxPx=0 " +
                "reusedBy=keyguard surface=keyguard",
            IosV3SizeChain.line(reused, "keyguard")
        )
    }

    @Test
    fun `home clock replaces an earlier non-home clock`() {
        val shade = IosV3SizeShare.own(
            IosV3SizeChain.resolve(null, 0, null, null, 30f),
            IosV3Surface.SHADE,
            "shade"
        )
        val home = IosV3SizeShare.own(
            IosV3SizeChain.resolve(null, 0, null, null, 40f),
            IosV3Surface.HOME,
            "home"
        )
        var owner = IosV3SizeShare.publishClock(null, shade, IosV3Surface.SHADE)
        assertEquals(shade, owner)
        owner = IosV3SizeShare.publishClock(owner, home, IosV3Surface.HOME)
        assertEquals(home, owner)
        assertEquals("home", owner!!.ownerSurface)
    }

    @Test
    fun `the first non-home clock is kept until home arrives`() {
        val shade = IosV3SizeShare.own(
            IosV3SizeChain.resolve(null, 0, null, null, 30f),
            IosV3Surface.SHADE,
            "shade"
        )
        val qs = IosV3SizeShare.own(
            IosV3SizeChain.resolve(null, 0, null, null, 50f),
            IosV3Surface.QS,
            "qs"
        )
        var owner = IosV3SizeShare.publishClock(null, shade, IosV3Surface.SHADE)
        owner = IosV3SizeShare.publishClock(owner, qs, IosV3Surface.QS)
        assertEquals(shade, owner)
        assertEquals("first", owner!!.ownerSurface)
    }

    @Test
    fun `reuseClock refuses STOCK_INK NONE and no owner`() {
        val stock = IosV3Size(
            IosV3SizeSource.STOCK_INK,
            38f,
            "stock",
            38,
            63,
            ownerSurface = "home",
            reusedBy = "home"
        )
        val none = IosV3Size(IosV3SizeSource.NONE, 0f, "none", 0, 0)
        assertNull(IosV3SizeShare.reuseClock(stock, "keyguard"))
        assertNull(IosV3SizeShare.reuseClock(none, "keyguard"))
        assertNull(IosV3SizeShare.reuseClock(null, "keyguard"))
    }

    @Test
    fun `publishClock ignores a STOCK_INK candidate`() {
        val clock = IosV3SizeShare.own(
            IosV3SizeChain.resolve(null, 0, null, null, 40f),
            IosV3Surface.HOME,
            "home"
        )
        val stock = IosV3Size(
            IosV3SizeSource.STOCK_INK,
            38f,
            "stock",
            38,
            63,
            ownerSurface = "first",
            reusedBy = "keyguard"
        )
        assertEquals(clock, IosV3SizeShare.publishClock(clock, stock, IosV3Surface.KEYGUARD))
        assertNull(IosV3SizeShare.publishClock(null, stock, IosV3Surface.KEYGUARD))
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

/** A leaf whose simple name carries the `wifi`/`wifiview` shape token so the router sees it. */
private class FakeWifiView(context: Context) : FrameLayout(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        // A real laid-out leaf sizes its icon; keep the fake child at the leaf size without a measure pass.
        getChildAt(0)?.layout(0, 0, r - l, b - t)
    }
}
