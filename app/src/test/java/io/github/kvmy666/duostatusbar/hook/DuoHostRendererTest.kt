package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer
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
 * R36b-L2: [DuoHostRenderer] is the per-row adapter design §2 asks for — it caches one [DuoVisual]
 * and one tint, and its draw is a single [DuoCanvasRing.draw]. These tests pin the parity, the M17
 * tint rule and the "no work in draw" contract, and they are the lifecycle gate (close stops delivery).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoHostRendererTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `renderer draw equals a direct ring draw for classic`() = parity(classic = true)

    @Test
    fun `renderer draw equals a direct ring draw for dual`() = parity(classic = false)

    private fun parity(classic: Boolean) {
        val state = state()
        try {
            val renderer = DuoHostRenderer(DuoCanvasRing(classic), state, BarTint.WHITE)
            try {
                val actual = render { renderer.draw(it, W, H) }
                val expected = render { canvas ->
                    DuoCanvasRing(classic).draw(canvas, W, H, state.currentVisual(), BarTint.WHITE)
                }
                assertPixels(expected, actual, "renderer must paint exactly ring.draw")
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `M17 resolveTint never reads the intensity int as a colour`() {
        val state = state()
        try {
            val renderer = DuoHostRenderer(DuoCanvasRing(true), state, BarTint.WHITE)
            try {
                assertEquals(
                    "an opaque black tint, not the 128 intensity",
                    BarTint.BLACK,
                    renderer.resolveTint(arrayOf<Any?>(listOf<Any>(), 128, 0xFF000000.toInt()))
                )
                assertEquals("resolveTint must not commit", BarTint.WHITE, renderer.tint)

                assertEquals(
                    BarTint.WHITE,
                    renderer.resolveTint(arrayOf<Any?>(listOf<Any>(), 0xFFFFFFFF.toInt()))
                )
                assertEquals(
                    "an absent colour resolves to 0 (keep)",
                    0,
                    renderer.resolveTint(arrayOf<Any?>())
                )
                assertEquals(
                    "a 0 colour resolves to 0 (keep)",
                    0,
                    renderer.resolveTint(arrayOf<Any?>(0))
                )
                assertEquals("no resolve call may change the cached tint", BarTint.WHITE, renderer.tint)
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `resolveTint only selects and onTint commits the stabilised value`() {
        val state = state()
        try {
            val renderer = DuoHostRenderer(DuoCanvasRing(true), state, BarTint.WHITE)
            try {
                val darkTheme = 0xFF3366CC.toInt()
                val resolved = renderer.resolveTint(arrayOf<Any?>(darkTheme))
                assertEquals(BarTint.BLACK, resolved)
                assertEquals("resolveTint must not change the cached tint", BarTint.WHITE, renderer.tint)

                renderer.onTint(resolved)
                assertEquals(
                    "the explicit commit stores the resolved monochrome value",
                    BarTint.BLACK,
                    renderer.tint
                )
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `a raw onDarkChanged burst cannot flip the cached tint without a commit`() {
        val state = state()
        try {
            val renderer = DuoHostRenderer(DuoCanvasRing(true), state, BarTint.WHITE)
            try {
                val black = arrayOf<Any?>(listOf<Any>(), 1f, BarTint.BLACK)
                val white = arrayOf<Any?>(listOf<Any>(), 0f, BarTint.WHITE)
                repeat(3) {
                    assertEquals(BarTint.BLACK, renderer.resolveTint(black))
                    assertEquals("a raw burst must not flip the stored tint", BarTint.WHITE, renderer.tint)
                    assertEquals(BarTint.WHITE, renderer.resolveTint(white))
                    assertEquals("a raw burst must not flip the stored tint", BarTint.WHITE, renderer.tint)
                }
                renderer.onTint(renderer.resolveTint(black))
                assertEquals("only an explicit commit flips it", BarTint.BLACK, renderer.tint)
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `a themed opaque ARGB is reduced to the monochrome contract on commit`() {
        val state = state()
        try {
            val renderer = DuoHostRenderer(DuoCanvasRing(true), state, BarTint.WHITE)
            try {
                // The archive stores the per-row tint from BarTint.fgColor, which is monochrome
                // (DuoRuntime.kt:622-623,650-653,1018). 0xFF3366CC has luma 98, so it is BLACK.
                val darkTheme = 0xFF3366CC.toInt()
                renderer.onTint(darkTheme)
                assertEquals(BarTint.monochrome(darkTheme), renderer.tint)
                assertEquals(BarTint.BLACK, renderer.tint)

                // The other extreme: a light theme resolves to WHITE, never to the raw ARGB.
                val lightTheme = 0xFFCC9933.toInt()
                renderer.onTint(renderer.resolveTint(arrayOf<Any?>(lightTheme)))
                assertEquals(BarTint.monochrome(lightTheme), renderer.tint)
                assertEquals(BarTint.WHITE, renderer.tint)
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `draw does no tint work and is stable across two frames`() {
        val state = state()
        try {
            var picks = 0
            val renderer = DuoHostRenderer(
                DuoCanvasRing(true),
                state,
                BarTint.WHITE
            ) { arguments ->
                picks++
                BarTint.pickTint(arguments)
            }
            try {
                val first = render { renderer.draw(it, W, H) }
                val second = render { renderer.draw(it, W, H) }
                assertEquals("draw must not call the tint picker", 0, picks)
                assertEquals(BarTint.WHITE, renderer.tint)
                assertPixels(first, second, "two draws with no change must be identical")
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `a state change reaches the next draw and close stops delivery`() {
        val state = state()
        try {
            val renderer = DuoHostRenderer(DuoCanvasRing(true), state, BarTint.WHITE)
            try {
                val before = state.currentVisual()
                state.applyBattery(77, plugged = false, status = 0)
                val updated = state.currentVisual()
                assertNotEquals(before, updated)

                val afterUpdate = render { renderer.draw(it, W, H) }
                val reference = render { canvas ->
                    DuoCanvasRing(true).draw(canvas, W, H, updated, BarTint.WHITE)
                }
                assertPixels(reference, afterUpdate, "the next draw must use the new state")

                renderer.close()
                val atClose = render { renderer.draw(it, W, H) }

                state.applyBattery(22, plugged = false, status = 0)
                val afterClose = render { renderer.draw(it, W, H) }
                assertPixels(atClose, afterClose, "a closed renderer keeps its cached visual")
            } finally {
                renderer.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `draw is only the ring and implements the contract`() {
        val code = code("DuoHostRenderer.kt")
        assertTrue(HostRenderer::class.java.isAssignableFrom(DuoHostRenderer::class.java))
        val body = functionBody(code, "override fun draw(")
        assertTrue(
            "draw must paint the ring with the cached visual and tint (single ALL pass)",
            body.contains("painter.draw(canvas, width, height, visual, color, DuoPart.ALL")
        )
        assertTrue(
            "the split path paints exactly two passes (RING + INDICATORS)",
            body.contains("DuoPart.RING") && body.contains("DuoPart.INDICATORS")
        )
        assertFalse("draw must not call BarTint", body.contains("BarTint."))
        assertFalse("draw must not reflect", body.contains("java.lang.reflect"))
        assertFalse("draw must not use getDeclared", body.contains("getDeclared"))
        assertFalse("draw must not read the state source", body.contains("state."))
        assertFalse("no reflection in the class", code.contains("java.lang.reflect"))
        assertFalse("no reflection in the class", code.contains("getDeclared"))
    }

    private fun state(): DuoState {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            wifi = WifiSample(
                rssi = -55, calc5 = 4, stockBars = 4, dots = 2,
                on = true, active = true, validated = true, source = "test"
            )
            cells = CellReading(
                samples = emptyList(),
                count = 5,
                defaultRaw = 4,
                defaultMaxIndex = 4,
                defaultDots = 4,
                defaultSub = -1,
                defaultSrc = SignalMapping.SRC_DEFAULT,
                airplane = false
            )
            generation = "5G"
        }
        return DuoState(context, sources = sources, log = {}).also { it.start() }
    }

    private fun render(block: (Canvas) -> Unit): Bitmap {
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BG)
        block(canvas)
        return bitmap
    }

    private fun assertPixels(expected: Bitmap, actual: Bitmap, message: String) {
        try {
            assertTrue(message, expected.sameAs(actual))
        } finally {
            expected.recycle()
            actual.recycle()
        }
    }

    private fun functionBody(code: String, signature: String): String {
        val start = code.indexOf(signature)
        require(start >= 0) { "missing $signature" }
        val open = code.indexOf('{', start)
        require(open >= 0) { "missing body for $signature" }
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return code.substring(open + 1, i)
                }
            }
        }
        error("unbalanced body for $signature")
    }

    private fun code(name: String): String = file(
        "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
    )

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private companion object {
        const val W = 107
        const val H = 121
        val BG = 0xFF101018.toInt()
    }
}
