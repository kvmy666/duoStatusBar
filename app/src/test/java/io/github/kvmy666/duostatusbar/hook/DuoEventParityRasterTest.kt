package io.github.kvmy666.duostatusbar.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Proves the Compact event fallback ([DuoEventArt]) draws the Rive scene's own event art, at every
 * element side the status bar can hand it (50, 100, 135 and 141 px; 141 is the p152 window cap).
 *
 * Two independent halves, both required:
 *
 * 1. **Scene is the source of truth.** The event subtree of `rive/duo/scene.rml` and
 *    `rive/duo/scene_old.rml` must be byte-identical, and every number [DuoEventArt] hard-codes must
 *    still be present in the scene (and vice versa). A change on either side fails.
 * 2. **Raster parity.** The scene's ink footprint (vertices + stroke caps/joins + the `eventGroup`
 *    rest offset) is mapped to pixels with the exact same width-only scale
 *    [RingGeometry]. The pixels [DuoCanvasRing] adds when an event is visible must land on that
 *    footprint: centre within 1 px, size within 2 px (antialias allowance), and idle must add none.
 *
 * This backs the KDoc claim in `DuoEventArt.kt` ("`DuoEventParityRasterTest` parses the scene").
 * JVM/Robolectric only; it renders with the real Skia backend (`GraphicsMode.NATIVE`), like
 * [R37ParityDumpTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoEventParityRasterTest {

    private val scene: String by lazy { readRive("scene.rml") }
    private val sceneOld: String by lazy { readRive("scene_old.rml") }

    // ------------------------------------------------------------------ repo-root scene lookup

    /** Same repo-root lookup as [IosGeometryParityTest]: run from `app/` or the repo root. */
    private fun readRive(name: String): String {
        val candidates = listOf(File("../rive/duo/$name"), File("rive/duo/$name"))
        val file = candidates.firstOrNull { it.isFile }
        assertTrue(
            "rive/duo/$name not found from ${File(".").absolutePath}",
            file != null
        )
        return file!!.readText()
    }

    // ------------------------------------------------------------------------------ RML helpers

    /**
     * The whole `<Node name="[name]" ...> ... </Node>` subtree, balancing nested `<Node>`s. This is
     * how the `eventSlot` block is extracted from both scenes.
     */
    private fun nodeBlock(source: String, name: String): String {
        val open = Regex("<Node\\b[^>]*\\bname=\"${Regex.escape(name)}\"[^>]*>").find(source)
        assertNotNull("node $name", open)
        val start = open!!.range.first
        var depth = 0
        var cursor = start
        while (cursor < source.length) {
            val nextOpen = source.indexOf("<Node", cursor)
            val nextClose = source.indexOf("</Node>", cursor)
            if (nextClose < 0) throw AssertionError("unclosed node $name")
            if (nextOpen in 0 until nextClose) {
                val gt = source.indexOf('>', nextOpen)
                val selfClosing = source.substring(nextOpen, gt + 1).trim().endsWith("/>")
                if (!selfClosing) depth++
                cursor = gt + 1
            } else {
                depth--
                cursor = nextClose + "</Node>".length
                if (depth == 0) return source.substring(start, cursor)
            }
        }
        throw AssertionError("unclosed node $name")
    }

    /** The `<Node ... name="[name]" ...>` opening tag. */
    private fun nodeOpen(source: String, name: String): String {
        val match = Regex("<Node\\b[^>]*\\bname=\"${Regex.escape(name)}\"[^>]*>").find(source)
        assertNotNull("node $name", match)
        return match!!.value
    }

    /** A `<Shape ... name="[name]" ...>` through its first `</Shape>` (shapes do not nest). */
    private fun shapeBlock(source: String, name: String): String {
        val open = Regex("<Shape\\b[^>]*\\bname=\"${Regex.escape(name)}\"[^>]*>").find(source)
        assertNotNull("shape $name", open)
        val end = source.indexOf("</Shape>", open!!.range.last + 1)
        assertTrue("closing shape $name", end > 0)
        return source.substring(open.range.first, end + "</Shape>".length)
    }

    /** The `<Shape ... name="[name]" ...>` opening tag. */
    private fun shapeOpen(source: String, name: String): String {
        val match = Regex("<Shape\\b[^>]*\\bname=\"${Regex.escape(name)}\"[^>]*>").find(source)
        assertNotNull("shape $name", match)
        return match!!.value
    }

    /** The first `[element]` opening tag inside [body]. */
    private fun tag(element: String, body: String): String {
        val match = Regex("<$element\\b[^>]*>", RegexOption.DOT_MATCHES_ALL).find(body)
        assertNotNull("$element in body", match)
        return match!!.value
    }

    /** A numeric attribute from an RML opening tag. */
    private fun attr(tag: String, name: String): Double {
        val match = Regex("\\b${Regex.escape(name)}=\"([-0-9.]+)\"").find(tag)
        assertNotNull("$name in $tag", match)
        return match!!.groupValues[1].toDouble()
    }

    private fun vertices(body: String): List<Pair<Double, Double>> =
        Regex("<StraightVertex x=\"([-0-9.]+)\" y=\"([-0-9.]+)\"").findAll(body)
            .map { it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }
            .toList()

    private fun assertVertices(body: String, expected: FloatArray, label: String) {
        val actual = vertices(body)
        assertEquals("$label vertex count", expected.size / 2, actual.size)
        for (i in actual.indices) {
            assertEquals("$label vertex $i x", expected[i * 2].toDouble(), actual[i].first, 0.001)
            assertEquals("$label vertex $i y", expected[i * 2 + 1].toDouble(), actual[i].second, 0.001)
        }
    }

    private fun animationBlock(source: String, name: String): String {
        val match = Regex(
            "<LinearAnimation\\b[^>]*\\bname=\"${Regex.escape(name)}\"[^>]*>(.*?)</LinearAnimation>",
            RegexOption.DOT_MATCHES_ALL
        ).find(source)
        assertNotNull("animation $name", match)
        return match!!.value
    }

    /** The inner block of one `propertyKey` on one keyed object. */
    private fun keyedProperty(animation: String, objectId: String, propertyKey: Int): String {
        val obj = Regex(
            "<KeyedObject objectId=\"${Regex.escape(objectId)}\">(.*?)</KeyedObject>",
            RegexOption.DOT_MATCHES_ALL
        ).find(animation)
        assertNotNull("object $objectId", obj)
        val prop = Regex(
            "<KeyedProperty propertyKey=\"$propertyKey\">(.*?)</KeyedProperty>",
            RegexOption.DOT_MATCHES_ALL
        ).find(obj!!.groupValues[1])
        assertNotNull("property $propertyKey of $objectId", prop)
        return prop!!.groupValues[1]
    }

    private fun frameValue(propertyBlock: String, frame: Int): Double {
        val match = Regex(
            "<KeyFrameDouble value=\"([-0-9.]+)\"[^>]*frame=\"$frame\"\\s*/>"
        ).find(propertyBlock)
        assertNotNull("frame $frame", match)
        return match!!.groupValues[1].toDouble()
    }

    private fun hex(color: Int): String = String.format("%08X", color.toLong() and 0xFFFFFFFFL)

    // ------------------------------------------------------------------------------------ tests

    @Test
    fun `both scenes carry the same event subtree and the Canvas slot pose`() {
        // scene.rml:227-564 and scene_old.rml:260-597 are the same block verbatim.
        val modern = nodeBlock(scene, "eventSlot")
        val legacy = nodeBlock(sceneOld, "eventSlot")
        assertEquals("eventSlot subtree must be byte-identical in both scenes", modern, legacy)

        // scene.rml:231 / scene_old.rml:264 - the rest pose the state machine keeps between events.
        val group = nodeOpen(modern, "eventGroup")
        assertTrue(group.contains("<Node name=\"eventGroup\" id=\"0:235\" x=\"-0.5\" y=\"1\" opacity=\"0\">"))
        assertEquals(DuoEventArt.EVENT_SLOT_X.toDouble(), attr(group, "x"), 0.001)
        assertEquals(DuoEventArt.EVENT_SLOT_Y.toDouble(), attr(group, "y"), 0.001)

        // scene.rml:3458-3465 - EventIdle keys the same x/y, so the Canvas rest offset is the scene rest.
        val idle = animationBlock(scene, "EventIdle")
        assertEquals(
            DuoEventArt.EVENT_SLOT_X.toDouble(),
            frameValue(keyedProperty(idle, "0:235", 13), 0),
            0.001
        )
        assertEquals(
            DuoEventArt.EVENT_SLOT_Y.toDouble(),
            frameValue(keyedProperty(idle, "0:235", 14), 0),
            0.001
        )

        for (type in EVENT_TYPES) assertTrue("${type.name} has Canvas art", DuoEventArt.hasArt(type.riveId))
    }

    @Test
    fun `alarm art matches the scene`() {
        // scene.rml:232-311 (scene_old.rml:265-344).
        val alarm = nodeBlock(scene, "eventAlarmIcon")

        // scene.rml:303-310 - body Ellipse 36x36, stroke 4.5.
        val body = shapeBlock(alarm, "eventAlarmBody")
        val ellipse = tag("Ellipse", body)
        assertTrue(ellipse.contains("<Ellipse width=\"36\" height=\"36\" originX=\"0.5\" originY=\"0.5\" name=\"Path\" />"))
        assertEquals((2 * DuoEventArt.ALARM_BODY_R).toDouble(), attr(ellipse, "width"), 0.001)
        assertEquals((2 * DuoEventArt.ALARM_BODY_R).toDouble(), attr(ellipse, "height"), 0.001)
        assertEquals(DuoEventArt.ALARM_BODY_STROKE.toDouble(), attr(tag("Stroke", body), "thickness"), 0.001)

        // scene.rml:257-272 - bells 14x14 at (x, y) = (+-12, -20).
        for (pair in listOf(
            "eventAlarmBellLeft" to -DuoEventArt.ALARM_BELL_X,
            "eventAlarmBellRight" to DuoEventArt.ALARM_BELL_X
        )) {
            val open = shapeOpen(alarm, pair.first)
            assertEquals("${pair.first} x", pair.second.toDouble(), attr(open, "x"), 0.001)
            assertEquals("${pair.first} y", DuoEventArt.ALARM_BELL_Y.toDouble(), attr(open, "y"), 0.001)
            val bell = tag("Ellipse", shapeBlock(alarm, pair.first))
            assertEquals("${pair.first} width", (2 * DuoEventArt.ALARM_BELL_R).toDouble(), attr(bell, "width"), 0.001)
            assertEquals("${pair.first} height", (2 * DuoEventArt.ALARM_BELL_R).toDouble(), attr(bell, "height"), 0.001)
        }

        // scene.rml:235-256 - legs (-7,16)->(-12,24) and (7,16)->(12,24), stroke 4.
        for (pair in listOf(
            "eventAlarmLegLeft" to DuoEventArt.ALARM_LEGS[0],
            "eventAlarmLegRight" to DuoEventArt.ALARM_LEGS[1]
        )) {
            val leg = shapeBlock(alarm, pair.first)
            assertVertices(leg, pair.second, pair.first)
            assertEquals("${pair.first} stroke", DuoEventArt.ALARM_LEG_STROKE.toDouble(), attr(tag("Stroke", leg), "thickness"), 0.001)
        }

        // scene.rml:273-294 - minute hand to y -10, hour hand to x 9, both stroke 3.
        val minute = shapeBlock(alarm, "eventAlarmMinuteHand")
        assertVertices(minute, floatArrayOf(0f, 0f, 0f, DuoEventArt.ALARM_MINUTE_Y), "minute")
        assertEquals(DuoEventArt.ALARM_HAND_STROKE.toDouble(), attr(tag("Stroke", minute), "thickness"), 0.001)
        val hour = shapeBlock(alarm, "eventAlarmHourHand")
        assertVertices(hour, floatArrayOf(0f, 0f, DuoEventArt.ALARM_HOUR_X, 0f), "hour")
        assertEquals(DuoEventArt.ALARM_HAND_STROKE.toDouble(), attr(tag("Stroke", hour), "thickness"), 0.001)

        // scene.rml:295-302 - centre pin 4x4.
        val pin = tag("Ellipse", shapeBlock(alarm, "eventAlarmPin"))
        assertEquals((2 * DuoEventArt.ALARM_PIN_R).toDouble(), attr(pin, "width"), 0.001)
        assertEquals((2 * DuoEventArt.ALARM_PIN_R).toDouble(), attr(pin, "height"), 0.001)
    }

    @Test
    fun `flashlight art matches the scene`() {
        // scene.rml:316-403 (scene_old.rml:349-436) - the node is scaled 2.321 and sits at y -2.
        val torch = nodeBlock(scene, "eventFlashlightIcon")
        val torchOpen = nodeOpen(scene, "eventFlashlightIcon")
        assertTrue(torchOpen.contains("<Node name=\"eventFlashlightIcon\" id=\"0:246\" opacity=\"0\" scaleX=\"2.321\" scaleY=\"2.321\" y=\"-2.0\">"))
        assertEquals(DuoEventArt.FLASHLIGHT_ICON_SCALE.toDouble(), attr(torchOpen, "scaleX"), 0.001)
        assertEquals(DuoEventArt.FLASHLIGHT_ICON_SCALE.toDouble(), attr(torchOpen, "scaleY"), 0.001)
        assertEquals(DuoEventArt.FLASHLIGHT_ICON_Y.toDouble(), attr(torchOpen, "y"), 0.001)

        // scene.rml:320-350 - inner/mid/outer cones, in Canvas table order, with their own alphas.
        val beamNames = listOf("eventFlashlightBeamFill", "eventFlashlightBeamMid", "eventFlashlightBeamOuter")
        for (i in beamNames.indices) {
            val beam = shapeBlock(torch, beamNames[i])
            assertVertices(beam, DuoEventArt.FLASHLIGHT_BEAMS[i], beamNames[i])
            assertTrue(
                "${beamNames[i]} colour",
                beam.contains("colorValue=\"${hex(DuoEventArt.FLASHLIGHT_BEAM_COLORS[i])}\"")
            )
        }

        // scene.rml:382-402 - torch body polygon.
        assertVertices(shapeBlock(torch, "eventFlashlightBody"), DuoEventArt.FLASHLIGHT_BODY, "body")

        // scene.rml:352-360 - head line at y -7.3, stroke 1.2.
        val headLine = shapeBlock(torch, "eventFlashlightHeadLine")
        assertVertices(
            headLine,
            floatArrayOf(
                -DuoEventArt.FLASHLIGHT_HEAD_LINE_X, DuoEventArt.FLASHLIGHT_HEAD_LINE_Y,
                DuoEventArt.FLASHLIGHT_HEAD_LINE_X, DuoEventArt.FLASHLIGHT_HEAD_LINE_Y
            ),
            "headLine"
        )
        assertEquals(DuoEventArt.FLASHLIGHT_HEAD_LINE_STROKE.toDouble(), attr(tag("Stroke", headLine), "thickness"), 0.001)
        assertTrue(shapeBlock(torch, "eventFlashlightHeadLine").contains("colorValue=\"${hex(DuoEventArt.FLASHLIGHT_DARK)}\""))

        // scene.rml:364-381 - toggle beads (1.8 circles at y 2.2 / -0.8) and the track pill (3.2x5.6 at y 0.7).
        val off = shapeBlock(torch, "eventFlashlightToggleOff")
        val offOpen = shapeOpen(torch, "eventFlashlightToggleOff")
        assertEquals(DuoEventArt.FLASHLIGHT_BEAD_OFF_Y.toDouble(), attr(offOpen, "y"), 0.001)
        assertEquals((2 * DuoEventArt.FLASHLIGHT_BEAD_R).toDouble(), attr(tag("Ellipse", off), "width"), 0.001)
        assertTrue(off.contains("colorValue=\"${hex(DuoEventArt.FLASHLIGHT_BEAD_OFF)}\""))
        val on = shapeBlock(torch, "eventFlashlightToggleOn")
        assertEquals(DuoEventArt.FLASHLIGHT_BEAD_ON_Y.toDouble(), attr(shapeOpen(torch, "eventFlashlightToggleOn"), "y"), 0.001)
        assertTrue(on.contains("colorValue=\"${hex(DuoEventArt.FLASHLIGHT_BEAD_ON)}\""))
        val track = shapeBlock(torch, "eventFlashlightToggleTrack")
        assertEquals(DuoEventArt.FLASHLIGHT_TRACK_Y.toDouble(), attr(shapeOpen(torch, "eventFlashlightToggleTrack"), "y"), 0.001)
        assertEquals(DuoEventArt.FLASHLIGHT_TRACK_W.toDouble(), attr(tag("Ellipse", track), "width"), 0.001)
        assertEquals(DuoEventArt.FLASHLIGHT_TRACK_H.toDouble(), attr(tag("Ellipse", track), "height"), 0.001)
        assertTrue(track.contains("colorValue=\"${hex(DuoEventArt.FLASHLIGHT_DARK)}\""))
    }

    @Test
    fun `screenshot art matches the scene`() {
        // scene.rml:407-491 (scene_old.rml:440-524).
        val shot = nodeBlock(scene, "eventScreenshotIcon")

        // scene.rml:410-457 - four brackets to (+-23, -21..21), stroke 4.
        val bracketNames = listOf(
            "eventScreenshotBracketTL", "eventScreenshotBracketTR",
            "eventScreenshotBracketBL", "eventScreenshotBracketBR"
        )
        for (i in bracketNames.indices) {
            val bracket = shapeBlock(shot, bracketNames[i])
            assertVertices(bracket, DuoEventArt.SCREENSHOT_BRACKETS[i], bracketNames[i])
            val stroke = tag("Stroke", bracket)
            assertEquals("${bracketNames[i]} stroke", DuoEventArt.SCREENSHOT_BRACKET_STROKE.toDouble(), attr(stroke, "thickness"), 0.001)
            assertTrue("${bracketNames[i]} round cap", stroke.contains("cap=\"round\""))
            assertTrue("${bracketNames[i]} round join", stroke.contains("join=\"round\""))
        }

        // scene.rml:458-474 - camera body, stroke 3.5, closed.
        val body = shapeBlock(shot, "eventScreenshotBody")
        assertVertices(body, DuoEventArt.SCREENSHOT_BODY, "body")
        assertTrue("screenshot body is closed", body.contains("isClosed=\"true\""))
        assertEquals(DuoEventArt.SCREENSHOT_BODY_STROKE.toDouble(), attr(tag("Stroke", body), "thickness"), 0.001)

        // scene.rml:475-482 - lens 13x13 at y 6, stroke 3.5.
        val lens = shapeBlock(shot, "eventScreenshotLens")
        assertEquals(DuoEventArt.SCREENSHOT_LENS_Y.toDouble(), attr(shapeOpen(shot, "eventScreenshotLens"), "y"), 0.001)
        assertEquals((2 * DuoEventArt.SCREENSHOT_LENS_R).toDouble(), attr(tag("Ellipse", lens), "width"), 0.001)
        assertEquals(DuoEventArt.SCREENSHOT_BODY_STROKE.toDouble(), attr(tag("Stroke", lens), "thickness"), 0.001)

        // scene.rml:483-490 - focus dot 4x4 at y 6.
        val dot = shapeBlock(shot, "eventScreenshotDot")
        assertEquals(DuoEventArt.SCREENSHOT_LENS_Y.toDouble(), attr(shapeOpen(shot, "eventScreenshotDot"), "y"), 0.001)
        assertEquals((2 * DuoEventArt.SCREENSHOT_DOT_R).toDouble(), attr(tag("Ellipse", dot), "width"), 0.001)
    }

    @Test
    fun `unlock art matches the scene and its open pose`() {
        // scene.rml:492-523 (scene_old.rml:525-556).
        val unlock = nodeBlock(scene, "eventUnlockIcon")

        // scene.rml:495-503 - body Rectangle 26x20 at y 7, radius 4.
        val body = shapeBlock(unlock, "eventUnlockBody")
        val rect = tag("Rectangle", body)
        assertEquals(DuoEventArt.UNLOCK_BODY_Y.toDouble(), attr(shapeOpen(unlock, "eventUnlockBody"), "y"), 0.001)
        assertEquals(DuoEventArt.UNLOCK_BODY_W.toDouble(), attr(rect, "width"), 0.001)
        assertEquals(DuoEventArt.UNLOCK_BODY_H.toDouble(), attr(rect, "height"), 0.001)
        assertEquals(DuoEventArt.UNLOCK_BODY_RADIUS.toDouble(), attr(rect, "cornerRadiusTL"), 0.001)
        assertEquals(DuoEventArt.UNLOCK_BODY_RADIUS.toDouble(), attr(rect, "cornerRadiusBR"), 0.001)

        // scene.rml:504-522 - the shackle starts at (0, 0), stroke 4.5, closed U.
        val shackleOpen = nodeOpen(unlock, "eventUnlockShackle")
        assertEquals(0.0, attr(shackleOpen, "x"), 0.001)
        assertEquals(0.0, attr(shackleOpen, "y"), 0.001)
        val shackle = shapeBlock(unlock, "eventUnlockShackleShape")
        assertVertices(shackle, DuoEventArt.UNLOCK_SHACKLE, "shackle")
        val stroke = tag("Stroke", shackle)
        assertEquals(DuoEventArt.UNLOCK_SHACKLE_STROKE.toDouble(), attr(stroke, "thickness"), 0.001)
        assertTrue("shackle round cap", stroke.contains("cap=\"round\""))
        assertTrue("shackle round join", stroke.contains("join=\"round\""))

        // scene.rml:3734-3754 - EventUnlock holds the shackle at (9, -2) from frame 54: the open pose.
        val animation = animationBlock(scene, "EventUnlock")
        assertEquals(
            "EventUnlock frame 54 shackle x",
            DuoEventArt.UNLOCK_OPEN_DX.toDouble(),
            frameValue(keyedProperty(animation, "0:303", 13), 54),
            0.001
        )
        assertEquals(
            "EventUnlock frame 54 shackle y",
            DuoEventArt.UNLOCK_OPEN_DY.toDouble(),
            frameValue(keyedProperty(animation, "0:303", 14), 54),
            0.001
        )
    }

    @Test
    fun `call art matches the scene`() {
        // scene.rml:525-562 (scene_old.rml:558-595).
        val call = nodeBlock(scene, "eventCallIcon")

        // scene.rml:525-539 - handset polyline, stroke 5.
        val handset = shapeBlock(call, "eventCallHandset")
        assertVertices(handset, DuoEventArt.CALL_HANDSET, "handset")
        val handsetStroke = tag("Stroke", handset)
        assertEquals(DuoEventArt.CALL_HANDSET_STROKE.toDouble(), attr(handsetStroke, "thickness"), 0.001)
        assertTrue("handset round cap", handsetStroke.contains("cap=\"round\""))
        assertTrue("handset round join", handsetStroke.contains("join=\"round\""))

        // scene.rml:540-561 - the two signal waves, stroke 3.
        val waveNames = listOf("eventCallWave1", "eventCallWave2")
        for (i in waveNames.indices) {
            val wave = shapeBlock(call, waveNames[i])
            assertVertices(wave, DuoEventArt.CALL_WAVES[i], waveNames[i])
            assertEquals("${waveNames[i]} stroke", DuoEventArt.CALL_WAVE_STROKE.toDouble(), attr(tag("Stroke", wave), "thickness"), 0.001)
        }
    }

    @Test
    fun `compact event ink matches the scene footprint at 50 100 135 and 141 px`() {
        // The middle slot is empty in the base: Wi-Fi off, no cellular text, no DND/airplane, no
        // percentage. The event overrides the empty slot, so the base/event diff is event ink only.
        val base = DuoMapping.visual(
            level = 75, charging = false, saver = false, showPercent = false,
            wifiLevel = 0, cellLevel = 0, airplane = false, dnd = false,
            wifiOn = false, wifiConnected = false, networkText = ""
        )

        val table = StringBuilder("\n  event        side  h   measured centre   expected centre   dC        measured w x h   expected w x h   dW   dH\n")
        for (side in SIDES) {
            val height = RingGeometry.elementHeightPx(side)
            val baseBitmap = render(base, side, height)
            for (type in EVENT_TYPES) {
                val event = base.copy(eventType = type.riveId, eventVisible = true)
                val measured = diffInk(baseBitmap, render(event, side, height), CHANNEL_DELTA)
                assertTrue("${type.name} drew no ink at side $side", measured.pixels > 0)

                val expected = pixelBounds(type, side, height)
                val dcx = measured.centerX - expected.centerX
                val dcy = measured.centerY - expected.centerY
                val dw = measured.width - expected.width
                val dh = measured.height - expected.height
                table.append(
                    String.format(
                        "  %-12s %4d %3d  %7.2f,%-7.2f  %7.2f,%-7.2f  %5.2f,%-5.2f  %5.1f x %-5.1f  %5.1f x %-5.1f  %4.1f %4.1f%n",
                        type.name, side, height,
                        measured.centerX, measured.centerY, expected.centerX, expected.centerY, dcx, dcy,
                        measured.width, measured.height, expected.width, expected.height, dw, dh
                    )
                )
                val message =
                    "${type.name} @ ${side}px measured=${measured.describe()} expected=${expected.describe()} " +
                        "deltas: dCentre=($dcx, $dcy) dSize=($dw, $dh)"
                assertTrue("centre x: $message", abs(dcx) <= 1.0f)
                assertTrue("centre y: $message", abs(dcy) <= 1.0f)
                assertTrue("width: $message", abs(dw) <= 2.0f)
                assertTrue("height: $message", abs(dh) <= 2.0f)

                // eventVisible=false must not paint the art: an idle event leaves the base untouched.
                val idle = base.copy(eventType = type.riveId, eventVisible = false)
                val idleInk = diffInk(baseBitmap, render(idle, side, height), CHANNEL_DELTA)
                assertEquals("${type.name} idle painted ${idleInk.pixels}px at side $side", 0, idleInk.pixels)
            }
        }
        println(table)
    }

    // --------------------------------------------------------------------------- raster helpers

    /** Renders one frame exactly like [R37ParityDumpTest] does, at the status-bar width-only scale. */
    private fun render(visual: DuoVisual, width: Int, height: Int): Bitmap {
        val ring = DuoCanvasRing(classic = false)
        ring.step(visual, DuoPart.ALL, 0L)
        val drawn = ring.step(visual, DuoPart.ALL, 10_000L)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        ring.draw(Canvas(bitmap), width, height, drawn, drawn.fgColor, DuoPart.ALL, 10_000L)
        return bitmap
    }

    /** Bounding box of pixels whose ARGB differs by more than [delta] in any channel. */
    private fun diffInk(a: Bitmap, b: Bitmap, delta: Int): InkBox {
        require(a.width == b.width && a.height == b.height) { "bitmap sizes differ" }
        var minX = a.width
        var minY = a.height
        var maxX = -1
        var maxY = -1
        var pixels = 0
        for (y in 0 until a.height) {
            for (x in 0 until a.width) {
                if (differs(a.getPixel(x, y), b.getPixel(x, y), delta)) {
                    pixels++
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
            }
        }
        return InkBox(minX, minY, maxX, maxY, pixels)
    }

    private fun differs(a: Int, b: Int, delta: Int): Boolean {
        for (shift in CHANNEL_SHIFTS) {
            if (abs(((a ushr shift) and 0xFF) - ((b ushr shift) and 0xFF)) > delta) return true
        }
        return false
    }

    /** The final art bbox in design units relative to the ring centre (the eventGroup offset included). */
    private fun designBounds(type: LiveEventType): FloatBox {
        // gx/gy is the scene's eventGroup rest (x -0.5, y 1); every shape below also carries its node
        // offsets and stroke half-widths, so these are the ink extents, not the path coordinates.
        val gx = DuoEventArt.EVENT_SLOT_X
        val gy = DuoEventArt.EVENT_SLOT_Y
        return when (type) {
            // Body r18 + stroke 4.5 -> +-20.25; bells r7 at y -20 -> -27; legs to y 24 + cap 2 -> 26.
            LiveEventType.ALARM -> FloatBox(gx - 20.25f, gy - 27f, gx + 20.25f, gy + 26f)
            // Beam outer: x +-17, y -18..-11; icon scale 2.321 then node y -2; body bottom y 11.
            // x = gx + 2.321 * +-17 = -39.957 .. 38.957
            // y = gy + (FLASHLIGHT_ICON_Y) + 2.321 * (-18 .. 11) = -42.778 .. 24.531
            LiveEventType.FLASHLIGHT -> FloatBox(
                gx + DuoEventArt.FLASHLIGHT_ICON_SCALE * -17f,
                gy + DuoEventArt.FLASHLIGHT_ICON_Y + DuoEventArt.FLASHLIGHT_ICON_SCALE * -18f,
                gx + DuoEventArt.FLASHLIGHT_ICON_SCALE * 17f,
                gy + DuoEventArt.FLASHLIGHT_ICON_Y + DuoEventArt.FLASHLIGHT_ICON_SCALE * 11f
            )
            // Brackets +-23 / -21..21 with stroke 4 round -> +-25 / -23..23.
            LiveEventType.SCREENSHOT -> FloatBox(gx - 25f, gy - 23f, gx + 25f, gy + 23f)
            // Body x -13..13, y -3..17; shackle at (9,-2) x 2..16, y -19.25..-0.75 with stroke 4.5 round.
            LiveEventType.UNLOCK -> FloatBox(gx - 13f, gy - 19.25f, gx + 18.25f, gy + 17f)
            // Handset -13..13 / -9..11 stroke 5; waves to x 23, y -8..3 stroke 3.
            LiveEventType.CALL -> FloatBox(gx - 15.5f, gy - 11.5f, gx + 24.5f, gy + 13.5f)
            else -> throw IllegalArgumentException("no event art for ${type.name}")
        }
    }

    /** Maps [designBounds] into host pixels with the same width-only mapping [DuoCanvasRing] uses. */
    private fun pixelBounds(type: LiveEventType, side: Int, height: Int): FloatBox {
        val bounds = designBounds(type)
        val k = side / RingGeometry.ARTBOARD_SIZE
        val cx = side / 2f
        val cy = height * RingGeometry.RING_CENTER_Y / RingGeometry.ARTBOARD_HEIGHT
        return FloatBox(
            cx + bounds.minX * k,
            cy + bounds.minY * k,
            cx + bounds.maxX * k,
            cy + bounds.maxY * k
        )
    }

    private class InkBox(
        val minX: Int,
        val minY: Int,
        val maxX: Int,
        val maxY: Int,
        val pixels: Int,
    ) {
        val width: Float get() = (maxX - minX + 1).toFloat()
        val height: Float get() = (maxY - minY + 1).toFloat()
        val centerX: Float get() = (minX + maxX + 1) / 2f
        val centerY: Float get() = (minY + maxY + 1) / 2f

        fun describe(): String =
            "[$minX,$minY..$maxX,$maxY] ${width}x${height} c=($centerX,$centerY) px=$pixels"
    }

    private class FloatBox(
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float,
    ) {
        val width: Float get() = maxX - minX
        val height: Float get() = maxY - minY
        val centerX: Float get() = (minX + maxX) / 2f
        val centerY: Float get() = (minY + maxY) / 2f

        fun describe(): String =
            "[$minX,$minY..$maxX,$maxY] ${width}x${height} c=($centerX,$centerY)"
    }

    private companion object {
        val EVENT_TYPES = listOf(
            LiveEventType.ALARM,
            LiveEventType.FLASHLIGHT,
            LiveEventType.SCREENSHOT,
            LiveEventType.UNLOCK,
            LiveEventType.CALL,
        )
        val SIDES = intArrayOf(50, 100, 135, 141)

        /** Any ARGB channel delta above this is counted as event ink (antialias noise below it is ignored). */
        const val CHANNEL_DELTA = 8
        val CHANNEL_SHIFTS = intArrayOf(24, 16, 8, 0)
    }
}
