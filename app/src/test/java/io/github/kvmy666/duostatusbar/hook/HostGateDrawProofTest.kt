package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRegistry
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R37 B4: the first real host draw emits one bounded `v3 host draw proof` line with the host's
 * geometry and visibility, never on later draws and never for a Duo host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostGateDrawProofTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val registry = HostGateRegistry()

    private val renderer = object : HostRenderer {
        override fun draw(canvas: Canvas, width: Int, height: Int) {}
    }

    @Before
    fun setUp() {
        registry.markInstalledForTest()
        L.clearRecentForTest()
    }

    @After
    fun tearDown() {
        registry.clear()
        L.clearRecentForTest()
    }

    private fun host(label: String): View {
        val view = FrameLayout(context)
        view.layout(0, 0, 30, 20)
        registry.register(view, renderer, 30, 20, label = label)
        return view
    }

    private fun countProofs(): Int =
        L.recentText().lineSequence().count { it.contains("v3 host draw proof:") }

    @Test
    fun `the first draw emits exactly one proof and the second emits none`() {
        val view = host("home")
        val canvas = Canvas(Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888))

        assertTrue(registry.drawViaHook(view, canvas))
        assertEquals("one proof for the first draw", 1, countProofs())
        val proof = L.recentText().lineSequence().first { it.contains("v3 host draw proof:") }
        assertTrue(proof, proof.contains("surface=home"))
        assertTrue(proof, proof.contains("at="))
        assertTrue(proof, proof.contains("bounds=0,0,30,20"))
        assertTrue(proof, proof.contains("size=30x20"))
        assertTrue(proof, proof.contains("globalVisible="))
        assertTrue(proof, proof.contains("alpha="))
        assertTrue(proof, proof.contains("vis="))
        assertTrue(proof, proof.contains("windowVis="))
        assertTrue(proof, proof.contains("attached="))
        assertTrue(proof, proof.contains("parent="))

        assertTrue(registry.drawViaHook(view, canvas))
        assertEquals("no second proof", 1, countProofs())
    }

    @Test
    fun `a long label keeps the draw proof within 240 characters`() {
        val view = host("l".repeat(400))
        val canvas = Canvas(Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888))

        assertTrue(registry.drawViaHook(view, canvas))
        val proof = L.recentText().lineSequence().first { it.contains("v3 host draw proof:") }
        // The ring prefix is the epoch (`<millis> `); the report message itself must be bounded.
        val message = proof.substring(proof.indexOf("v3 host draw proof:"))
        assertTrue("the proof line must be bounded: ${message.length}", message.length <= 240)
        assertEquals("the line is cut, not dropped", 240, message.length)
    }

    @Test
    fun `a Duo host label emits no proof line`() {
        val view = host("duo-home")
        val canvas = Canvas(Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888))

        assertTrue(registry.drawViaHook(view, canvas))
        assertEquals("Duo hosts keep only the existing draw line", 0, countProofs())
    }
}
