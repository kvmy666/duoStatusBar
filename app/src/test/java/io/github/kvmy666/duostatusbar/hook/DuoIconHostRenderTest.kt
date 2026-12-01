package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The render provider contract for the next wave: each surface gets the shared snapshot with its own
 * foreground colour. Measured on 20261130-122727, where the main bar wanted black and the keyguard
 * wanted white for the same status.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostRenderTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        BarTint.reset()
    }

    @After
    fun tearDown() {
        BarTint.reset()
    }

    private class FakeElement(override val ui: View) : DuoElement {
        override var part: DuoPart = DuoPart.ALL
        override val rendererName: String = "Canvas"
        override val isReady: Boolean = true
        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) {}
        override fun render(v: DuoVisual) {}
        override fun reveal(ms: Int) {}
        override fun teardown() {}
    }

    private fun visual(): DuoVisual = DuoMapping.visual(
        level = 50,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 2,
        cellLevel = 3,
        airplane = false
    )

    @Test
    fun `each element gets its own foreground and every other field is unchanged`() {
        val main = FakeElement(FrameLayout(context))
        val keyguard = FakeElement(FrameLayout(context))
        val v = visual()
        val provider: (DuoElement) -> Int = { if (it === main) Color.BLACK else Color.WHITE }

        val mainVisual = visualForElement(v, main, provider)
        val keyguardVisual = visualForElement(v, keyguard, provider)

        assertEquals(Color.BLACK, mainVisual.fgColor)
        assertEquals(Color.BLACK, mainVisual.tint)
        assertEquals(Color.WHITE, keyguardVisual.fgColor)
        assertEquals(Color.WHITE, keyguardVisual.tint)
        // Everything besides the neutral foreground/tint pair is the same snapshot.
        assertEquals(v.copy(fgColor = Color.BLACK, tint = Color.BLACK), mainVisual)
        assertEquals(v.copy(fgColor = Color.WHITE, tint = Color.WHITE), keyguardVisual)
        assertEquals(v.percentText, mainVisual.percentText)
        assertEquals(v.middleMode, keyguardVisual.middleMode)
    }

    @Test
    fun `a fixed battery state colour is not replaced`() {
        val main = FakeElement(FrameLayout(context))
        val keyguard = FakeElement(FrameLayout(context))
        val charging = DuoMapping.visual(
            level = 50,
            charging = true,
            saver = false,
            showPercent = true,
            wifiLevel = 2,
            cellLevel = 3,
            airplane = false
        )
        // Charging is a fixed state colour: it is not the bar's ink, so it must survive the copy.
        assertEquals(Colors.GREEN_CHARGING, charging.tint)
        assertNotEquals(charging.fgColor, charging.tint)
        val provider: (DuoElement) -> Int = { if (it === main) Color.BLACK else Color.WHITE }

        val mainVisual = visualForElement(charging, main, provider)
        val keyguardVisual = visualForElement(charging, keyguard, provider)

        assertEquals(Color.BLACK, mainVisual.fgColor)
        assertEquals(Color.WHITE, keyguardVisual.fgColor)
        assertEquals(Colors.GREEN_CHARGING, mainVisual.tint)
        assertEquals(Colors.GREEN_CHARGING, keyguardVisual.tint)
    }

    @Test
    fun `the keyguard contact sheet shows the neutral pair moving together`() {
        // reproof-A/B-keyguard.png (20261130): the main bar draws black ink while the stock keyguard
        // icons are white. The shared snapshot is the main bar's (black fg + neutral black tint); the
        // keyguard must take white for both its ring and its percentage/dots, not just the ring.
        val main = FakeElement(FrameLayout(context))
        val keyguard = FakeElement(FrameLayout(context))
        val v = DuoMapping.visual(
            level = 50,
            charging = false,
            saver = false,
            showPercent = true,
            wifiLevel = 2,
            cellLevel = 3,
            airplane = false,
            fgColor = Colors.BLACK
        )
        assertEquals(v.fgColor, v.tint)
        val provider: (DuoElement) -> Int = { if (it === main) Color.BLACK else Color.WHITE }

        val keyguardVisual = visualForElement(v, keyguard, provider)

        assertEquals(Color.WHITE, keyguardVisual.fgColor)
        assertEquals("percentage/dots (tint) follow the keyguard foreground", Color.WHITE, keyguardVisual.tint)
    }

    @Test
    fun `a null provider returns the same instance`() {
        val main = FakeElement(FrameLayout(context))
        val v = visual()

        val same = visualForElement(v, main, null)
        assertSame("a null provider must not copy the snapshot", v, same)
        assertEquals(v.fgColor, same.fgColor)
    }

    @Test
    fun `shade-open moves the home pair to black while the keyguard stays white`() {
        val (homeRoot, homeIcon) = surfaceWithTint(BarTint.WHITE)
        val (keyguardRoot, _) = surfaceWithTint(BarTint.WHITE)
        val main = FakeElement(FrameLayout(context).also { homeRoot.addView(it) })
        val keyguard = FakeElement(FrameLayout(context).also { keyguardRoot.addView(it) })
        val provider: (DuoElement) -> Int = { element ->
            if (element === main) {
                BarTint.fgColor(context, homeRoot)
            } else {
                BarTint.fgColor(context, keyguardRoot)
            }
        }
        val v = visual()

        val before = visualForElement(v, main, provider)
        assertEquals(Color.WHITE, before.fgColor)
        assertEquals(Color.WHITE, before.tint)

        // The shade opens and its own stock icons turn black; the keyguard icons stay white.
        homeIcon.imageTintList = ColorStateList.valueOf(BarTint.BLACK)
        BarTint.seedSurface(homeRoot, force = true)

        val homeAfter = visualForElement(v, main, provider)
        assertEquals(Color.BLACK, homeAfter.fgColor)
        assertEquals("the percentage/dots (tint) follow the home foreground", Color.BLACK, homeAfter.tint)
        val keyguardAfter = visualForElement(v, keyguard, provider)
        assertEquals(Color.WHITE, keyguardAfter.fgColor)
        assertEquals(Color.WHITE, keyguardAfter.tint)
    }

    @Test
    fun `a light-to-dark sequence carries both fields per element`() {
        val (homeRoot, homeIcon) = surfaceWithTint(BarTint.WHITE)
        val (keyguardRoot, keyguardIcon) = surfaceWithTint(BarTint.WHITE)
        val main = FakeElement(FrameLayout(context).also { homeRoot.addView(it) })
        val keyguard = FakeElement(FrameLayout(context).also { keyguardRoot.addView(it) })
        val provider: (DuoElement) -> Int = { element ->
            if (element === main) {
                BarTint.fgColor(context, homeRoot)
            } else {
                BarTint.fgColor(context, keyguardRoot)
            }
        }
        val v = visual()

        val light = listOf(
            visualForElement(v, main, provider),
            visualForElement(v, keyguard, provider)
        )
        light.forEach {
            assertEquals(Color.WHITE, it.fgColor)
            assertEquals(Color.WHITE, it.tint)
        }

        homeIcon.imageTintList = ColorStateList.valueOf(BarTint.BLACK)
        keyguardIcon.imageTintList = ColorStateList.valueOf(BarTint.BLACK)
        BarTint.seedSurface(homeRoot, force = true)
        BarTint.seedSurface(keyguardRoot, force = true)

        val dark = listOf(
            visualForElement(v, main, provider),
            visualForElement(v, keyguard, provider)
        )
        dark.forEach {
            assertEquals(Color.BLACK, it.fgColor)
            assertEquals(Color.BLACK, it.tint)
        }
    }

    private fun surfaceWithTint(color: Int): Pair<FrameLayout, ImageView> {
        val root = FrameLayout(context)
        val icon = ImageView(context).apply { imageTintList = ColorStateList.valueOf(color) }
        root.addView(icon)
        BarTint.registerSurface(root)
        return root to icon
    }
}
