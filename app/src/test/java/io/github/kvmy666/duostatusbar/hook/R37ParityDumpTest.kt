package io.github.kvmy666.duostatusbar.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * R37 parity evidence tool (not a gate): renders the Compact painter for a fixed set of states at
 * 240 x 272 (artboard x 2) and writes, next to each PNG, the exact view-model values [DuoBinder]
 * would write for the same [DuoVisual] as Rive CLI `--data=name=value` lines. `tools/r37-parity.sh`
 * feeds those lines to a x2-wrapped copy of the scene, so both renderers draw the same state at the
 * same size and the diff is numeric, not eyeballed.
 *
 * Skipped unless `R37_PARITY_OUT` is set, so the normal suite never writes files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R37ParityDumpTest {

    @Test
    fun `dump compact renders and rive data for the parity cases`() {
        val outPath = System.getenv("R37_PARITY_OUT")
        assumeTrue("R37_PARITY_OUT not set", !outPath.isNullOrEmpty())
        val out = File(outPath!!).apply { mkdirs() }
        for ((style, classic) in listOf("classic" to true, "dual" to false)) {
            for ((name, visual) in cases()) {
                val ring = DuoCanvasRing(classic)
                ring.step(visual, DuoPart.ALL, 0L)
                val v = ring.step(visual, DuoPart.ALL, 10_000L)
                val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                ring.draw(Canvas(bitmap), W, H, v, v.fgColor, DuoPart.ALL, 10_000L)
                File(out, "$style-$name-compact.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                File(out, "$style-$name.data").writeText(dataLines(visual).joinToString("\n") + "\n")
            }
        }
    }

    private fun cases(): List<Pair<String, DuoVisual>> {
        fun base(
            level: Int = 75,
            charging: Boolean = false,
            wifi: Int = 3,
            cell: Int = 4,
            airplane: Boolean = false,
            dnd: Boolean = false,
            wifiOn: Boolean = true,
            text: String = "",
        ) = DuoMapping.visual(
            level = level,
            charging = charging,
            saver = false,
            showPercent = true,
            wifiLevel = wifi,
            cellLevel = cell,
            airplane = airplane,
            dnd = dnd,
            wifiOn = wifiOn,
            wifiConnected = wifiOn && wifi > 0,
            networkText = text,
        )
        val list = mutableListOf(
            "base75" to base(),
            "base10" to base(level = 10),
            "base100" to base(level = 100),
            "charging75" to base(charging = true),
            "cell5g" to base(wifi = 0, cell = 3, wifiOn = false, text = "5G"),
            "dnd" to base(dnd = true),
            "airplane" to base(wifi = 0, cell = 0, airplane = true, wifiOn = false),
            "cell2" to base(cell = 2),
        )
        for (type in listOf(
            LiveEventType.ALARM,
            LiveEventType.FLASHLIGHT,
            LiveEventType.SCREENSHOT,
            LiveEventType.UNLOCK,
            LiveEventType.CALL,
        )) {
            list += "event-${type.name.lowercase()}" to
                base().copy(eventType = type.riveId, eventVisible = true)
        }
        return list
    }

    /** The same names and values [DuoBinder.write] binds, as Rive CLI `--data` arguments. */
    private fun dataLines(v: DuoVisual): List<String> {
        fun hex(c: Int) = String.format("%08X", c)
        val n = linkedMapOf(
            "trimLeftEnd" to v.trimLeftEnd,
            "trimRightEnd" to v.trimRightEnd,
            "leftArc" to v.leftArc,
            "rightArc" to v.rightArc,
            "trackOpacity" to v.trackOpacity,
            "percentFontSize" to v.percentFontSize,
            "percentY" to v.percentY,
            "batteryLineStart" to v.batteryLineStart,
            "middleY" to v.middleY,
            "middleScale" to v.middleScale,
            "boltY" to v.boltY,
            "ringOpacity" to v.ringOpacity,
            "indicatorsOpacity" to v.indicatorsOpacity,
            "wifiLevel" to v.wifiLevel.toFloat(),
            "cell1Opacity" to v.cell1Opacity,
            "cell2Opacity" to v.cell2Opacity,
            "cell3Opacity" to v.cell3Opacity,
            "cell4Opacity" to v.cell4Opacity,
            "moon1Opacity" to v.moon1Opacity,
            "moon2Opacity" to v.moon2Opacity,
            "moon3Opacity" to v.moon3Opacity,
            "moon4Opacity" to v.moon4Opacity,
            "moon1Scale" to v.moon1Opacity * DotMoonMotion.DOT_SCALE,
            "moon2Scale" to v.moon2Opacity * DotMoonMotion.DOT_SCALE,
            "moon3Scale" to v.moon3Opacity * DotMoonMotion.DOT_SCALE,
            "moon4Scale" to v.moon4Opacity * DotMoonMotion.DOT_SCALE,
            "centerMoonOpacity" to v.centerMoonOpacity,
            "centerMoonScale" to v.centerMoonOpacity * DotMoonMotion.DOT_SCALE,
            "middleMode" to v.middleMode.toFloat(),
            "eventType" to v.eventType.toFloat(),
        )
        val lines = n.map { (k, value) -> "$k=$value" }.toMutableList()
        lines += "tint=${hex(v.tint)}"
        lines += "fgColor=${hex(v.fgColor)}"
        lines += "percentText=${v.percentText}"
        lines += "networkText=${v.networkText}"
        lines += "visible=${v.visible}"
        lines += "charging=${v.charging}"
        lines += "animateCharge=${v.animateCharge}"
        lines += "eventVisible=${v.eventVisible}"
        return lines
    }

    private companion object {
        const val W = 240
        const val H = 272
    }
}
