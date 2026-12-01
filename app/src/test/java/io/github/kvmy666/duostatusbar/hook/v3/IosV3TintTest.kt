package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The v3 tint seed and receiver (`.pm/R28-report.md` Q4 tint matrix; `.pm/out-r28/attach-points.md` §5
 * and §10 `tintSeed`).
 *
 * [IosV3TintReader.pick] is the AGENTS.md M17 guard: HyperOS 3 passes the dark intensity as an Int, so
 * only an Int with a non-zero alpha byte can be a resolved colour. The seed reads the stock node's own
 * colour; there is no Settings write and no delayed callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3TintTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class TintReceiverView(context: Context) : View(context) {
        @Suppress("unused")
        fun onDarkChanged(areas: Any?, intensity: Float, tint: Int) {
        }
    }

    @After
    fun tearDown() {
        IosV3TintHooks.reset()
    }

    @Test
    fun `seed reads a TextView current text colour`() {
        // attach-points §5: the stock battery/percentage TextView owns the icon colour.
        val text = TextView(context).apply { setTextColor(0xFF123456.toInt()) }
        val tint = IosV3TintReader.seed(text)
        assertEquals(0xFF123456.toInt(), tint.color)
        assertEquals("text", tint.source)
    }

    @Test
    fun `seed reads an ImageView image tint`() {
        // attach-points §5: the battery icon ImageView carries imageTintList.
        val image = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(0xFFABCDEF.toInt())
        }
        val tint = IosV3TintReader.seed(image)
        assertEquals(0xFFABCDEF.toInt(), tint.color)
        assertEquals("image", tint.source)
    }

    @Test
    fun `seed reads a background tint`() {
        // attach-points §5 fallback order: background tint after text/image.
        val view = View(context).apply {
            backgroundTintList = ColorStateList.valueOf(0xFF00AA55.toInt())
        }
        val tint = IosV3TintReader.seed(view)
        assertEquals(0xFF00AA55.toInt(), tint.color)
        assertEquals("background", tint.source)
    }

    @Test
    fun `seed reads a compound drawable tint after a transparent text colour`() {
        // attach-points §5: compound-drawable tint is the last stock source.
        val text = TextView(context).apply {
            setTextColor(Color.TRANSPARENT)
            compoundDrawableTintList = ColorStateList.valueOf(0xFFAABBCC.toInt())
        }
        val tint = IosV3TintReader.seed(text)
        assertEquals(0xFFAABBCC.toInt(), tint.color)
        assertEquals("image", tint.source)
    }

    @Test
    fun `seed ignores transparent colours and falls back to white`() {
        // attach-points §5: an unreadable stock node seeds white rather than guessing black.
        val image = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(0x00112233)
        }
        assertEquals(IosV3Tint(Color.WHITE, "seed"), IosV3TintReader.seed(image))
        assertEquals(IosV3Tint(Color.WHITE, "seed"), IosV3TintReader.seed(View(context)))
    }

    @Test
    fun `pick returns the first Int with a non-zero alpha byte`() {
        // AGENTS M17: only a resolved ARGB colour counts.
        assertEquals(0xFF112233.toInt(), IosV3TintReader.pick(arrayOf(emptyList<Any>(), 40, 0xFF112233.toInt())))
        assertEquals(0xFFAA00BB.toInt(), IosV3TintReader.pick(arrayOf<Any?>("x", 0xFFAA00BB.toInt())))
        assertNull(IosV3TintReader.pick(arrayOf<Any?>(0, 1.0f, 0x00112233)))
        assertNull(IosV3TintReader.pick(arrayOf<Any?>(50f)))
        assertNull(IosV3TintReader.pick(arrayOf<Any?>()))
    }

    @Test
    fun `pick ignores an int intensity and returns the tint`() {
        // AGENTS M17: HyperOS 3 passes the intensity as an Int (0..255, alpha byte 0).
        assertEquals(0xFF445566.toInt(), IosV3TintReader.pick(arrayOf(0, 20, 0xFF445566.toInt())))
    }

    @Test
    fun `receiver attach is guarded when the node has no hookable method`() {
        // attach-points §5: a node without onDarkChanged returns false and never disturbs the bar.
        val receiver = IosV3TintReceiver { }
        assertFalse(receiver.attach(View(context)))
        receiver.detach()
    }

    @Test
    fun `receiver accepts its own instance and ignores another instance`() {
        // attach-points §5 callback shape: onDarkChanged(areas, intensity, tint); the seam stands in for
        // XposedBridge, which is a throwing stub under Robolectric. The class hook fires for every bar, so
        // the receiver must compare `thisObject` against the node it attached.
        var installedClass: Class<*>? = null
        var installedMethod: String? = null
        var sink: ((Any?, Array<Any?>) -> Unit)? = null
        var unhooks = 0
        IosV3TintHooks.install = { cls, method, callback ->
            if (cls != TintReceiverView::class.java) {
                null
            } else {
                installedClass = cls
                installedMethod = method
                sink = callback
                { unhooks++ }
            }
        }
        val view = TintReceiverView(context)
        val other = TintReceiverView(context)
        var seen = 0
        val receiver = IosV3TintReceiver { seen = it }

        assertTrue(receiver.attach(view))
        assertSame(TintReceiverView::class.java, installedClass)
        assertEquals("onDarkChanged", installedMethod)

        sink?.invoke(view, arrayOf(emptyList<Any>(), 25, 0xFF102030.toInt()))
        assertEquals(0xFF102030.toInt(), seen)

        seen = 0
        sink?.invoke(other, arrayOf(emptyList<Any>(), 25, 0xFF445566.toInt()))
        assertEquals(0, seen)

        receiver.detach()
        assertEquals(1, unhooks)
        receiver.detach()
        assertEquals(1, unhooks)

        seen = 0
        sink?.invoke(view, arrayOf(emptyList<Any>(), 25, 0xFF778899.toInt()))
        assertEquals(0, seen)
        assertFalse(receiver.attach(View(context)))
    }
}
