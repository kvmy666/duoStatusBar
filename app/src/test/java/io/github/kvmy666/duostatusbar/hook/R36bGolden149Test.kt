package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
 * R36b-P2int Step 0, comparison half; R37-A2 re-baselined.
 *
 * The lane rewrite made [DuoCanvasView] a thin adapter over [DuoCanvasRing]; its own equality test only
 * proves the adapter agrees with the painter it delegates to, which is self-referential. This test is
 * the independent gate: it renders the merged [DuoCanvasView] over the exact Step-0 matrix, encodes each
 * frame as PNG, and compares against the checked-in goldens.
 *
 * The reference set moved to `r36b/goldenR37` for the deliberate R37-A2 Canvas parity change: the
 * charging bolt now uses the Rive scene's 15x20 design-unit geometry (was a 0.55-scaled normalized
 * path) and the percentage uses the scene's face plus its 2.4-unit stroke. `r36b/golden149` stays in the
 * repo untouched as the pre-change reference; see `r36b/goldenR37/LEDGER.md`.
 *
 * Two checks per entry: (a) the SHA-256 of the encoded PNG bytes, and (b) the decoded pixels via
 * [Bitmap.sameAs]. Any difference writes `<name>-expected.png`, `<name>-actual.png` and
 * `<name>-diff.png` (pixel XOR) to `build/r36b-golden-diff/` and fails naming every mismatch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R36bGolden149Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `merged view reproduces the R37 golden painter byte for byte`() {
        verifyManifest()
        val entries = matrix()
        assertEquals("matrix size", TOTAL, entries.size)

        var checked = 0
        val mismatches = ArrayList<String>()

        for (entry in entries) {
            val goldenBytes = resource("$RES/${
                entry.fileName
            }")
            val actual = render(entry.stylePref, visualFor(entry.level, entry.variant, entry.tintColor))
            val actualBytes = encode(actual)
            val goldenBitmap = decode(goldenBytes)
            try {
                val goldenSha = sha256(goldenBytes)
                val actualSha = sha256(actualBytes)
                val samePixels = goldenBitmap.sameAs(actual)
                if (goldenSha != actualSha || !samePixels) {
                    val first = diffAndReport(entry.fileName, goldenBytes, actualBytes, goldenBitmap, actual)
                    mismatches.add(
                        "${entry.fileName}: sha(expected=$goldenSha actual=$actualSha) " +
                            "samePixels=$samePixels firstDiff=$first"
                    )
                }
                checked++
            } finally {
                goldenBitmap.recycle()
                actual.recycle()
            }
        }

        assertEquals("checked entries", TOTAL, checked)
        assertTrue(
            "${mismatches.size} golden mismatch(es); diff images in ${diffDir().absolutePath}:\n" +
                mismatches.joinToString("\n"),
            mismatches.isEmpty()
        )
    }

    // ----------------------------------------------------------------------------- manifest

    private fun verifyManifest() {
        val text = String(resource("$RES/manifest.tsv"), Charsets.UTF_8)
        val rows = text.lineSequence().filter { it.isNotBlank() }.toList()
        assertEquals("manifest row count", TOTAL, rows.size)

        val manifest = rows.associateBy { it.substringBefore('\t') }
        assertEquals("manifest unique names", TOTAL, manifest.size)

        for (entry in matrix()) {
            val row = manifest[entry.fileName]
                ?: throw AssertionError("manifest missing ${entry.fileName}")
            val cols = row.split('\t')
            assertEquals("manifest columns for ${entry.fileName}", 7, cols.size)
            assertEquals(entry.fileName, cols[0])
            assertEquals("sha length for ${entry.fileName}", 64, cols[1].length)
            assertEquals("WxH for ${entry.fileName}", "${W}x${H}", cols[2])
            assertEquals("style for ${entry.fileName}", entry.styleKey, cols[3])
            assertEquals("level for ${entry.fileName}", entry.level, cols[4].toInt())
            assertEquals("variant for ${entry.fileName}", entry.variant, cols[5])
            assertEquals("tint for ${entry.fileName}", entry.tintKey, cols[6])
            // The golden file itself must exist on the test classpath.
            resource("$RES/${entry.fileName}")
        }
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
        const val RES = "r36b/goldenR37"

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

    private fun decode(bytes: ByteArray): Bitmap {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw AssertionError("cannot decode golden PNG")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { String.format(Locale.ROOT, "%02x", it) }

    private fun resource(name: String): ByteArray {
        val stream = javaClass.classLoader?.getResourceAsStream(name)
            ?: throw AssertionError("missing test resource $name")
        return stream.use { it.readBytes() }
    }

    private fun diffDir(): File = File("build/r36b-golden-diff").absoluteFile.apply { mkdirs() }

    /**
     * Writes expected/actual/diff PNGs for one mismatch and returns the first differing pixel as
     * `(x, y)`, or "pixels-equal" when only the PNG encoding differs.
     */
    private fun diffAndReport(
        name: String,
        expectedBytes: ByteArray,
        actualBytes: ByteArray,
        expected: Bitmap,
        actual: Bitmap,
    ): String {
        val dir = diffDir()
        File(dir, "$name-expected.png").writeBytes(expectedBytes)
        File(dir, "$name-actual.png").writeBytes(actualBytes)

        var first: Pair<Int, Int>? = null
        val diff = Bitmap.createBitmap(expected.width, expected.height, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until expected.height) {
                for (x in 0 until expected.width) {
                    val e = expected.getPixel(x, y)
                    val a = actual.getPixel(x, y)
                    val d = e xor a
                    if (d != 0) {
                        if (first == null) first = x to y
                        diff.setPixel(x, y, d or 0xFF000000.toInt())
                    } else {
                        diff.setPixel(x, y, 0xFF000000.toInt())
                    }
                }
            }
            val out = ByteArrayOutputStream()
            diff.compress(Bitmap.CompressFormat.PNG, 100, out)
            File(dir, "$name-diff.png").writeBytes(out.toByteArray())
        } finally {
            diff.recycle()
        }
        return first?.let { "(${it.first}, ${it.second})" } ?: "pixels-equal-encoding-differs"
    }
}
