package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.DuoStockHold
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R32b: a Duo -> iOS switch must never let the stale stock hold define the v3 size.
 *
 * Phone evidence: `v3 host: surface=home measured=97x17 blockSize=97x17` then
 * `v3 attach: none surface=home reason=host_unproven`. The iOS size owner measured the stock
 * Wi-Fi/mobile ink while Duo's hold was still in force. The guard rejects a held/hidden stock node
 * and refuses to cache a non-alpha fallback; a released, visible stock node still measures the same
 * 35 px alpha ink the healthy 131 path uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3StockInkSwitchTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        DuoStockHold.clear()
        DuoStockHold.markInstalledForTest()
    }

    @After
    fun tearDown() {
        DuoStockHold.releaseAll()
        DuoStockHold.clear()
    }

    @Test
    fun `five duo to ios cycles over four surfaces never expose a stale stock ink`() {
        val bars = List(4) { stockBar(inkPx = 35, boxPx = 63) }
        val surfaces = listOf("home", "keyguard", "shade", "qs")

        repeat(5) { cycle ->
            bars.forEachIndexed { index, bar ->
                val label = "cycle $cycle ${surfaces[index]}"
                DuoStockHold.hold(bar.battery, "duo-$cycle-$index")
                assertTrue("$label: the Duo hold must own the battery", DuoStockHold.holds(bar.battery))
                assertNull(
                    "$label: a held stock must not be measured",
                    IosV3Ink.measure(bar.root, bar.battery)
                )

                DuoStockHold.releaseAll()
                assertFalse("$label: the release must hand the stock back", DuoStockHold.holds(bar.battery))
                // The release queues requestLayout; emulate the deferred frame before measuring again.
                bar.relayout()

                val ink = IosV3Ink.measure(bar.root, bar.battery)
                assertEquals("$label: the healthy 131 ink is unchanged", 35, ink?.px)
                assertEquals(63, ink?.boxPx)
                assertEquals("alpha", ink?.source)
            }
        }
    }

    @Test
    fun `a non-alpha intrinsic fallback never becomes the size owner`() {
        val bar = stockBar(inkPx = 0, boxPx = 63, drawable = BlankIntrinsicDrawable(17))
        val ink = IosV3Ink.measure(bar.root, bar.battery)
        assertEquals("the fallback ladder still reports the intrinsic", 17, ink?.px)
        assertEquals("intrinsic", ink?.source)

        val engine = IosV3Engine(context, "com.android.systemui")
        engine.remeasureStockInk(bar.root, bar.battery)
        assertNull(
            "an intrinsic fallback must never be cached as the stock ink",
            engine.measuredStockInkForTest()
        )
    }

    @Test
    fun `a fallback never overwrites an existing alpha cache`() {
        val engine = IosV3Engine(context, "com.android.systemui")
        val healthy = stockBar(inkPx = 35, boxPx = 63)
        engine.remeasureStockInk(healthy.root, healthy.battery)
        assertEquals(35, engine.measuredStockInkForTest())

        val fallback = stockBar(inkPx = 0, boxPx = 63, drawable = BlankIntrinsicDrawable(17))
        engine.remeasureStockInk(fallback.root, fallback.battery)

        assertEquals(
            "the good alpha measurement must survive a later fallback",
            35,
            engine.measuredStockInkForTest()
        )
    }

    @Test
    fun `a visible released stock still caches the healthy alpha ink`() {
        val bar = stockBar(inkPx = 35, boxPx = 63)
        val engine = IosV3Engine(context, "com.android.systemui")

        engine.remeasureStockInk(bar.root, bar.battery)

        assertEquals("the 131 measurement is unchanged", 35, engine.measuredStockInkForTest())
    }

    @Test
    fun `a hidden or zero sized stock node is rejected`() {
        val hiddenBattery = stockBar(inkPx = 35, boxPx = 63)
        hiddenBattery.battery.visibility = View.INVISIBLE
        assertNull(IosV3Ink.measure(hiddenBattery.root, hiddenBattery.battery))

        val hidden = stockBar(inkPx = 35, boxPx = 63)
        hidden.wifi.visibility = View.INVISIBLE
        assertNull(IosV3Ink.measure(hidden.root, hidden.battery))

        val zero = stockBar(inkPx = 35, boxPx = 63)
        zero.wifi.layout(0, 0, 0, 0)
        assertNull(IosV3Ink.measure(zero.root, zero.battery))
    }

    private class StockBar(
        val root: FrameLayout,
        val battery: View,
        val wifi: SwitchFakeWifiView,
        val image: ImageView,
        val boxPx: Int
    ) {
        fun relayout() {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(boxPx, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 300, boxPx)
            battery.layout(0, 0, 64, boxPx)
            wifi.layout(0, 0, 20, boxPx)
            image.layout(0, 0, image.measuredWidth.coerceAtLeast(20), image.measuredHeight.coerceAtLeast(boxPx))
        }
    }

    private fun stockBar(inkPx: Int, boxPx: Int, drawable: Drawable? = null): StockBar {
        val root = FrameLayout(context)
        val battery = View(context)
        val wifi = SwitchFakeWifiView(context)
        val image = ImageView(context)
        image.setImageDrawable(drawable ?: bandDrawable(inkPx, boxPx))
        wifi.addView(image, FrameLayout.LayoutParams(20, boxPx))
        root.addView(battery, FrameLayout.LayoutParams(64, boxPx))
        root.addView(wifi, FrameLayout.LayoutParams(20, boxPx))
        root.layout(0, 0, 300, boxPx)
        battery.layout(0, 0, 64, boxPx)
        wifi.layout(0, 0, 20, boxPx)
        image.layout(0, 0, 20, boxPx)
        return StockBar(root, battery, wifi, image, boxPx)
    }

    private fun bandDrawable(inkPx: Int, boxPx: Int): Drawable {
        val bitmap = Bitmap.createBitmap(20, boxPx, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val top = (boxPx - inkPx) / 2
        Canvas(bitmap).drawRect(5f, top.toFloat(), 15f, (top + inkPx).toFloat(), paint)
        return BitmapDrawable(context.resources, bitmap)
    }
}

/** A visible, measured Wi-Fi leaf so [IosV3HideRouter.wifiNodes] finds it. */
private class SwitchFakeWifiView(context: Context) : FrameLayout(context)

/** A visible drawable with a 17 px intrinsic but no drawn alpha (the stale fallback shape). */
private class BlankIntrinsicDrawable(private val height: Int) : Drawable() {

    override fun draw(canvas: Canvas) = Unit

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicHeight(): Int = height

    override fun getIntrinsicWidth(): Int = 20
}
