package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * R25 L2-1: the live leaf reload path.
 *
 * The measured leaves are plain ImageViews (`AnimatedImageView id=wifi_signal`,
 * `ImageView id=mobile_type`), and `AnimatedImageView.setImageResource` drops a repeated id
 * (`AnimatedImageView.smali:281-301`), so the refresh must clear the drawable first
 * (`setImageDrawable(null)` resets `mDrawableId`, `:259-268`) and then ask `Resources` again.
 *
 * The fixture sizes are the measured slot rects: A075F `wifi_signal 36x26`, `mobile_signal 24x26`
 * (`duo-report-20261129-194635/diagnostics.txt:814,831`); G780F `wifi_signal 51x39`,
 * `mobile_signal 41x39`, `mobile_type 39x39` (`duo-report-20261130-182617/diagnostics-dump.txt:133-156`);
 * the A185F shade `mobile_type 39x39` (`duo-report-20261130-010945/diagnostics-dump.txt:376`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosLeafRefreshRobolectricTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class RecordingView(context: Context) : ImageView(context) {
        val calls = ArrayList<String>()
        var layoutRequests = 0
        var layouts = 0

        override fun setImageDrawable(drawable: Drawable?) {
            calls.add("drawable:${if (drawable == null) "null" else "drawable"}")
        }

        override fun setImageResource(resId: Int) {
            calls.add("resource:$resId")
        }

        override fun requestLayout() {
            layoutRequests++
        }

        override fun layout(l: Int, t: Int, r: Int, b: Int) {
            layouts++
        }
    }

    private class ThrowingView(context: Context) : ImageView(context) {
        override fun setImageResource(resId: Int) {
            throw IllegalStateException("no resources for $resId")
        }
    }

    @Before
    fun setUp() {
        IosLeafBinds.resetForTest()
    }

    @Test
    fun `reload clears the drawable then asks resources again`() {
        val view = RecordingView(context)
        assertTrue(IosLeafBinds.reloadLeaf(view, 42))
        assertEquals(listOf("drawable:null", "resource:42"), view.calls)
    }

    @Test
    fun `a throwing view fails silent`() {
        val view = ThrowingView(context)
        assertFalse(IosLeafBinds.reloadLeaf(view, 42))
    }

    @Test
    fun `the refresh pass reloads a role leaf and skips one without an id`() {
        val root = FrameLayout(context)
        val wifi = RecordingView(context).apply { id = 0x7f0a0001 }
        IosLeafBinds.roleForTest(wifi, "wifi_signal")
        IosLeafBinds.recordForTest(wifi, 42)
        root.addView(wifi)
        val mobile = RecordingView(context).apply { id = 0x7f0a0002 }
        IosLeafBinds.roleForTest(mobile, "mobile_signal")
        IosLeafBinds.recordForTest(mobile, 0)
        root.addView(mobile)
        val other = RecordingView(context).apply { id = 0x7f0a0003 }
        root.addView(other)

        IosStatusIconRefresh.bindRoots { listOf(root) }
        IosStatusIconRefresh.request("samsung")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("drawable:null", "resource:42"), wifi.calls)
        assertTrue(mobile.calls.isEmpty())
        assertTrue(other.calls.isEmpty())

        val lines = IosStatusIconRefresh.diagnosticLines()
        assertTrue(
            "expected a separate leaves line, got $lines",
            lines.any {
                it == "ios v2 leaves: family=samsung leaves=2 reloaded=1 failed=0 skipped=1 " +
                    "roles=wifi:1,cell:1,label:0"
            }
        )
    }

    @Test
    fun `a fresh oxygenos activation reloads an already bound leaf`() {
        // R30 fix 7: after v3 stops and V2 activates again, the map is published but the leaf bound
        // before it still holds stock. The activation pass must clear and re-ask Resources.
        val root = FrameLayout(context)
        val wifi = RecordingView(context).apply { id = 0x7f0a0001 }
        IosLeafBinds.roleForTest(wifi, "wifi_signal")
        IosLeafBinds.recordForTest(wifi, 42)
        root.addView(wifi)

        IosStatusIconRefresh.bindRoots { listOf(root) }
        L.clearRecentForTest()
        IosStatusIconRefresh.requestActivation("oxygenos")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("drawable:null", "resource:42"), wifi.calls)
        val log = L.recentText()
        assertTrue(
            "expected the activation refresh line, got $log",
            log.contains(
                "ios v2 refresh: family=oxygenos pass=activation " +
                    "leaves=1 reloaded=1 failed=0 skipped=0"
            )
        )
    }

    @Test
    fun `two leaves with the same numeric id keep different roles`() {
        // Every app package publishes the same 0x7f ids; the role must follow the view, not the id.
        val wifi = ImageView(context).apply { id = 0x7f0a0001 }
        val mobile = ImageView(context).apply { id = 0x7f0a0001 }
        IosLeafBinds.roleForTest(wifi, "wifi_signal")
        IosLeafBinds.roleForTest(mobile, "mobile_signal")

        assertEquals(IosLeafRole.WIFI, IosLeafBinds.roleFor(wifi))
        assertEquals(IosLeafRole.CELL, IosLeafBinds.roleFor(mobile))
    }

    @Test
    fun `a plain image view is owned only when its bind was recorded`() {
        // A plain ImageView declares no mDrawableId field, so only the recorder can supply the id.
        val recorded = ImageView(context).apply { id = 0x7f0a0010 }
        IosLeafBinds.roleForTest(recorded, "mobile_type")
        IosLeafBinds.recordForTest(recorded, 42)
        assertEquals(42, IosLeafBinds.lastId(recorded))
        assertTrue(
            shouldReloadLeaf(
                engineActive = true,
                mapped = true,
                glyph = false,
                id = IosLeafBinds.lastId(recorded)
            )
        )

        val unrecorded = ImageView(context).apply { id = 0x7f0a0011 }
        IosLeafBinds.roleForTest(unrecorded, "mobile_type")
        assertEquals(0, IosLeafBinds.lastId(unrecorded))
        assertFalse(
            shouldReloadLeaf(
                engineActive = true,
                mapped = true,
                glyph = false,
                id = IosLeafBinds.lastId(unrecorded)
            )
        )
    }

    @Test
    fun `the reload path never changes the measured slot geometry`() {
        // The measured G780F leaves: mobile_type 39x39, wifi_signal 51x39, mobile_signal 41x39
        // (duo-report-20261130-182617/diagnostics-dump.txt:133-156).
        val fixtures = listOf(
            Fixture("G780F wifi", 51, 39),
            Fixture("G780F mobile", 41, 39),
            Fixture("G780F data type", 39, 39)
        )
        for (fixture in fixtures) {
            val view = ImageView(context)
            view.layoutParams = FrameLayout.LayoutParams(fixture.width, fixture.height)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(fixture.width, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(fixture.height, View.MeasureSpec.EXACTLY)
            view.measure(widthSpec, heightSpec)
            view.layout(0, 0, fixture.width, fixture.height)
            val beforeWidth = view.width
            val beforeHeight = view.height
            val beforeParams = view.layoutParams
            assertEquals(fixture.label, fixture.width, beforeWidth)
            assertEquals(fixture.label, fixture.height, beforeHeight)

            assertTrue(
                fixture.label,
                IosLeafBinds.reloadLeaf(view, android.R.drawable.ic_delete)
            )

            assertEquals("${fixture.label} width", beforeWidth, view.width)
            assertEquals("${fixture.label} height", beforeHeight, view.height)
            assertSame("${fixture.label} layout params", beforeParams, view.layoutParams)
            assertEquals(fixture.label, fixture.width, view.layoutParams.width)
            assertEquals(fixture.label, fixture.height, view.layoutParams.height)
        }
    }

    @Test
    fun `the reload source never touches geometry`() {
        // Secondary guard only; the real-ImageView test above is the evidence.
        val source = leafSource().readText()
        for (token in listOf("layoutParams", "setLayoutParams", "requestLayout", ".layout(")) {
            assertFalse("IosLeafRefresh.kt must never touch geometry: $token", source.contains(token))
        }
    }

    private data class Fixture(val label: String, val width: Int, val height: Int)

    private fun leafSource(): File {
        val relative = "io/github/kvmy666/duostatusbar/hook/IosLeafRefresh.kt"
        val candidates = listOf(
            File("src/main/java/$relative"),
            File("app/src/main/java/$relative"),
            File("../app/src/main/java/$relative"),
            File(System.getProperty("user.dir"), "src/main/java/$relative")
        )
        val direct = candidates.firstOrNull { it.isFile }
        if (direct != null) return direct
        val resource = javaClass.classLoader?.getResource(relative)
        requireNotNull(resource) { "IosLeafRefresh.kt not found from ${File(".").absolutePath}" }
        return File(resource.toURI())
    }
}
