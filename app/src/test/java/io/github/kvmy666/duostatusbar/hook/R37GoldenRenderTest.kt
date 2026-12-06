package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * R37-A2 golden generator for the deliberate Canvas parity change.
 *
 * This is the writer half of [R36bGolden149Test]'s new reference set. It iterates the exact same
 * matrix (2 styles x 5 levels x 6 variants x 2 tints, 240x272), renders the production
 * [DuoCanvasView] the same way the verifier does, and writes each PNG plus a headerless 7-column
 * `manifest.tsv` to `R37_GOLDEN_OUT`.
 *
 * It is opt-in: with the variable unset the test is skipped, so CI never rewrites goldens. To
 * regenerate after an intentional painter change:
 *
 * ```
 * R37_GOLDEN_OUT=<absolute app/src/test/resources/r36b/goldenR37> \
 *   ./gradlew :app:testDebugUnitTest --rerun-tasks --tests '*R37GoldenRenderTest'
 * ```
 *
 * `--rerun-tasks` is required: Gradle does not track the environment variable as a task input, so a
 * previous skipped run would otherwise leave the task UP-TO-DATE and write nothing.
 *
 * The old `r36b/golden149` set is kept untouched as the pre-change reference.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R37GoldenRenderTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `generate the R37 golden set when R37_GOLDEN_OUT is set`() {
        val outPath = System.getenv("R37_GOLDEN_OUT")?.takeIf { it.isNotBlank() }
        assumeTrue("R37_GOLDEN_OUT not set; golden generator skipped", outPath != null)
        val out = File(outPath!!)
        assertTrue("cannot create $out", out.isDirectory || out.mkdirs())

        val entries = matrix()
        assertTrue("matrix size", entries.size == TOTAL)

        val manifest = StringBuilder()
        for (entry in entries) {
            val bitmap = render(entry.stylePref, visualFor(entry.level, entry.variant, entry.tintColor))
            try {
                val bytes = encode(bitmap)
                File(out, entry.fileName).writeBytes(bytes)
                manifest.append(entry.fileName)
                    .append('\t').append(sha256(bytes))
                    .append('\t').append("${W}x${H}")
                    .append('\t').append(entry.styleKey)
                    .append('\t').append(entry.level)
                    .append('\t').append(entry.variant)
                    .append('\t').append(entry.tintKey)
                    .append('\n')
            } finally {
                bitmap.recycle()
            }
        }
        File(out, "manifest.tsv").writeText(manifest.toString(), Charsets.UTF_8)
    }

    // ----------------------------------------------------------------------------- matrix

    private data class MatrixEntry(
        val styleKey: String,
        val stylePref: String,
        val level: Int,
        val variant: String,
        val tintKey: String,
        val tintColor: Int,
    ) {
        val fileName: String
            get() = "${styleKey}__level-${level.toString().padStart(3, '0')}__${variant}__${tintKey}.png"
    }

    private companion object {
        const val W = 240
        const val H = 272
        const val TOTAL = 120

        val LEVELS = intArrayOf(10, 43, 50, 75, 100)

        val STYLES = listOf(
            "classic" to DuoPrefs.DESIGN_OLD,
            "dual" to DuoPrefs.DESIGN_NEW,
        )

        val TINTS = listOf(
            "white" to DuoMapping.WHITE,
            "black" to DuoMapping.BLACK,
        )

        val VARIANTS = listOf("base", "wifi", "cell", "dnd", "airplane", "charging")

        fun matrix(): List<MatrixEntry> {
            val entries = ArrayList<MatrixEntry>(TOTAL)
            for ((styleKey, stylePref) in STYLES) {
                for (level in LEVELS) {
                    for (variant in VARIANTS) {
                        for ((tintKey, tintColor) in TINTS) {
                            entries.add(
                                MatrixEntry(styleKey, stylePref, level, variant, tintKey, tintColor)
                            )
                        }
                    }
                }
            }
            return entries
        }

        fun visualFor(level: Int, variant: String, tint: Int): DuoVisual {
            val v = when (variant) {
                "base" -> Variant(3, 4, false, false, true, true, false, "")
                "wifi" -> Variant(4, 0, false, false, true, true, false, "")
                "cell" -> Variant(0, 3, false, false, false, false, false, "5G")
                "dnd" -> Variant(3, 4, false, true, true, true, false, "")
                "airplane" -> Variant(0, 0, true, false, false, false, false, "")
                "charging" -> Variant(3, 4, false, false, true, true, true, "")
                else -> throw IllegalArgumentException("unknown variant $variant")
            }
            return DuoMapping.visual(
                level = level,
                charging = v.charging,
                saver = false,
                showPercent = true,
                wifiLevel = v.wifiLevel,
                cellLevel = v.cellLevel,
                airplane = v.airplane,
                dnd = v.dnd,
                fgColor = tint,
                wifiOn = v.wifiOn,
                wifiConnected = v.wifiConnected,
                networkText = v.networkText,
            )
        }
    }

    private data class Variant(
        val wifiLevel: Int,
        val cellLevel: Int,
        val airplane: Boolean,
        val dnd: Boolean,
        val wifiOn: Boolean,
        val wifiConnected: Boolean,
        val charging: Boolean,
        val networkText: String,
    )

    // ----------------------------------------------------------------------------- rendering

    private fun render(style: String, visual: DuoVisual): Bitmap {
        val view = DuoCanvasView(context, DuoPart.ALL, style)
        view.start()
        view.render(visual)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, W, H)
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        view.teardown()
        return bitmap
    }

    private fun encode(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        assertTrue("PNG encode failed", bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { String.format(Locale.ROOT, "%02x", it) }
}
