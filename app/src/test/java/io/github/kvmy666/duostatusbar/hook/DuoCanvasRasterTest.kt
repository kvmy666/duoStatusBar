package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

/**
 * Renders the real [DuoCanvasView] in both designs at the status-bar artboard scale.
 *
 * This is the raster guard for AGENTS C9/M13: the Canvas fallback must draw the same geometry the
 * Rive scene binds. The two designs are genuinely different, and the classic one is NOT the dual
 * ring with the left half removed:
 *
 * * classic (`scene_old.rml`: two ring halves + four bottom dots at `:801-821`, centre moon at
 *   `:1028`) - the "single" logo look;
 * * dual (`scene.rml`: battery line + eight mirrored dots, centre moon at `:1241`).
 *
 * The assertions are red against the invented classic drawing (dual dots on the right only) and
 * green once the classic branch draws its own four dots in the bottom arc.
 *
 * Evidence PNGs go to `R35_RENDER_OUT` (fallback `build/r35-renders`): the raw canvases plus
 * side-by-side strips against the owner's references, on a readable dark background.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoCanvasRasterTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private companion object {
        const val W = 240
        const val H = 272

        /** Dark, readable background for the evidence images (owner references are light too). */
        val BG = 0xFF101018.toInt()

        /** Luminance above this counts as drawn ink over [BG]. */
        const val INK_LUM = 48
    }

    @Test
    fun `classic canvas draws the four bottom dots and no dual-side dots`() {
        val bitmap = render(DuoPrefs.DESIGN_OLD)

        for (p in RingGeometry.CLASSIC_CELL_DOT_POSITIONS) {
            val (x, y) = seat(p[0], p[1])
            assertTrue(
                "classic bottom dot missing at (${p[0]}, ${p[1]}) -> ($x, $y)",
                ink(bitmap, x, y, 3)
            )
        }

        // The strict dual seats (index 0, the bottom dot) and their mirror must stay blank inside
        // the classic ring's inner edge. A 2 px disc stays ~1 unit short of the 51.5/8 stroke.
        val dual = RingGeometry.CELL_DOT_POSITIONS[0]
        val (dx, dy) = seat(dual[0], dual[1])
        assertFalse(
            "invented dual dot drawn in classic at (${dual[0]}, ${dual[1]}) -> ($dx, $dy)",
            ink(bitmap, dx, dy, 2)
        )
        val (mx, my) = seat(-dual[0], dual[1])
        assertFalse(
            "invented dual mirror dot drawn in classic at (${-dual[0]}, ${dual[1]}) -> ($mx, $my)",
            ink(bitmap, mx, my, 2)
        )
    }

    @Test
    fun `dual canvas draws both mirrored dot rows`() {
        val bitmap = render(DuoPrefs.DESIGN_NEW)

        for (p in RingGeometry.CELL_DOT_POSITIONS) {
            val (x, y) = seat(p[0], p[1])
            assertTrue("dual right dot missing at (${p[0]}, ${p[1]})", ink(bitmap, x, y, 3))
            val (mx, my) = seat(-p[0], p[1])
            assertTrue("dual left mirror dot missing at (${-p[0]}, ${p[1]})", ink(bitmap, mx, my, 3))
        }
    }

    @Test
    fun `evidence renders the classic and dual canvases side by side with the references`() {
        val classic = render(DuoPrefs.DESIGN_OLD)
        val dual = render(DuoPrefs.DESIGN_NEW)

        val out = File(System.getenv("R35_RENDER_OUT")?.takeIf { it.isNotBlank() }
            ?: "build/r35-renders")
        out.mkdirs()

        write(classic, File(out, "single-canvas.png"))
        write(dual, File(out, "dual-canvas.png"))

        compose(
            File(out, "single-canvas-vs-logo.png"),
            classic,
            decode(R.mipmap.ic_launcher_foreground),
            decode(R.drawable.classic_demo)
        )
        compose(
            File(out, "dual-canvas-vs-reference.png"),
            dual,
            decode(R.drawable.design_dual)
        )
    }

    // ----------------------------------------------------------------------------- rendering

    private fun render(designStyle: String): Bitmap {
        val view = DuoCanvasView(context, DuoPart.ALL, designStyle)
        view.start()
        view.render(
            DuoMapping.visual(
                level = 50,
                charging = false,
                saver = false,
                showPercent = true,
                wifiLevel = 3,
                cellLevel = 4,
                airplane = false
            )
        )
        view.measure(
            View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, W, H)
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BG)
        view.draw(canvas)
        view.teardown()
        return bitmap
    }

    /** Design-unit seat -> pixel centre, matching [DuoCanvasView]'s own scale and ring centre. */
    private fun seat(x: Float, y: Float): Pair<Int, Int> {
        val scale = W / RingGeometry.ARTBOARD_SIZE
        val cx = W / 2f
        val cy = H * RingGeometry.RING_CENTER_Y / RingGeometry.ARTBOARD_HEIGHT
        return (cx + x * scale).roundToInt() to (cy + y * scale).roundToInt()
    }

    /** Any sufficiently bright pixel inside a disc of [radius] px around (x, y). */
    private fun ink(bitmap: Bitmap, x: Int, y: Int, radius: Int): Boolean {
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                if (dx * dx + dy * dy > radius * radius) continue
                val px = bitmap.getPixel(
                    (x + dx).coerceIn(0, bitmap.width - 1),
                    (y + dy).coerceIn(0, bitmap.height - 1)
                )
                val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                if (lum > INK_LUM) return true
            }
        }
        return false
    }

    // ------------------------------------------------------------------------------ evidence

    private fun decode(resId: Int): Bitmap =
        BitmapFactory.decodeResource(context.resources, resId)

    private fun write(bitmap: Bitmap, file: File) {
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Dark strip: rendered canvas first, then each reference scaled to the canvas height. */
    private fun compose(target: File, canvasShot: Bitmap, vararg references: Bitmap) {
        val gap = 12
        val panels = ArrayList<Bitmap>()
        panels.add(canvasShot)
        for (ref in references) {
            val h = H
            val w = (ref.width.toFloat() / ref.height * h).roundToInt().coerceAtLeast(1)
            panels.add(Bitmap.createScaledBitmap(ref, w, h, true))
        }
        val totalW = panels.sumOf { it.width } + gap * (panels.size - 1)
        val strip = Bitmap.createBitmap(totalW, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(strip)
        canvas.drawColor(BG)
        var x = 0f
        for (panel in panels) {
            canvas.drawBitmap(panel, x, 0f, null)
            x += panel.width + gap
        }
        write(strip, target)
        strip.recycle()
        for (i in 1 until panels.size) panels[i].recycle()
    }
}
