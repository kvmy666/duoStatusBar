package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The pure mapping between [DuoSettings] and the live-preview per-surface/per-piece placement.
 *
 * Every mapping must be exhaustive, independent (one surface/piece never writes another), clamp to the
 * settings bounds, and reset without touching the mode or any non-v3 setting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3LivePreviewSettingsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val base = DuoSettings(
        enabled = false,
        showPercent = true,
        iosMode = true,
        iosV3Mode = DuoPrefs.IOS_V3_ADVANCED
    )

    private val qsValues = IosV3SurfacePlacement(xDp = -31, yDp = -32, scalePercent = 66)

    private val surfaceValues = mapOf(
        IosV3PreviewSurface.HOME to IosV3SurfacePlacement(xDp = 11, yDp = 12, scalePercent = 111),
        IosV3PreviewSurface.KEYGUARD to IosV3SurfacePlacement(xDp = -13, yDp = -14, scalePercent = 88),
        // R35 item 2: the shade surface has no keys of its own; it reads the QS placement.
        IosV3PreviewSurface.SHADE to qsValues,
        IosV3PreviewSurface.QS to qsValues
    )

    private val pieceValues = mapOf(
        IosV3PreviewPiece.CELL to IosV3PiecePlacement(IosV3PreviewPiece.CELL, 7, 8, 120),
        IosV3PreviewPiece.WIFI to IosV3PiecePlacement(IosV3PreviewPiece.WIFI, -9, -10, 90),
        IosV3PreviewPiece.BATTERY to IosV3PiecePlacement(IosV3PreviewPiece.BATTERY, 17, 18, 150)
    )

    @Test
    fun `shade placement reads the qs keys and ignores the retired shade keys`() {
        // A store that still carries the old shade values must not move the shade surface: QS is the
        // single owner after R35 item 2.
        val settings = base.copy(
            iosV3ShadeX = 21, iosV3ShadeY = 22, iosV3ShadeScale = 133,
            iosV3QsX = -31, iosV3QsY = -32, iosV3QsScale = 66
        )
        assertEquals(qsValues, surfacePlacement(settings, IosV3PreviewSurface.SHADE))
        assertEquals(qsValues, surfacePlacement(settings, IosV3PreviewSurface.QS))

        val written = withSurfacePlacement(
            settings,
            IosV3PreviewSurface.SHADE,
            IosV3SurfacePlacement(xDp = 5, yDp = 6, scalePercent = 77)
        )
        assertEquals("a shade edit writes the QS owner", 5, written.iosV3QsX)
        assertEquals(6, written.iosV3QsY)
        assertEquals(77, written.iosV3QsScale)
        assertEquals("the retired shade keys stay untouched", 21, written.iosV3ShadeX)
        assertEquals(22, written.iosV3ShadeY)
        assertEquals(133, written.iosV3ShadeScale)
    }

    @Test
    fun `all surfaces round trip, shade aliases quick settings and pieces stay independent`() {
        var settings = base
        for ((surface, placement) in surfaceValues) {
            settings = withSurfacePlacement(settings, surface, placement)
        }

        for ((surface, placement) in surfaceValues) {
            assertEquals(placement, surfacePlacement(settings, surface))
        }
        assertEquals(
            "the shade surface must follow Quick Settings",
            surfacePlacement(settings, IosV3PreviewSurface.QS),
            surfacePlacement(settings, IosV3PreviewSurface.SHADE)
        )
        assertEquals("mode must not be changed by a surface write", base.iosV3Mode, settings.iosV3Mode)
        assertEquals("non-v3 fields must be preserved", base.enabled, settings.enabled)
        assertEquals("non-v3 fields must be preserved", base.showPercent, settings.showPercent)
        assertEquals("non-v3 fields must be preserved", base.iosMode, settings.iosMode)

        for (piece in IosV3PreviewPiece.entries) {
            assertEquals(
                "a surface write must not move a piece",
                IosV3PiecePlacement(piece),
                piecePlacement(settings, piece)
            )
        }
    }

    @Test
    fun `all three piece mappings round trip and stay independent`() {
        var settings = base
        for ((piece, placement) in pieceValues) {
            settings = withPiecePlacement(settings, piece, placement)
        }

        for ((piece, placement) in pieceValues) {
            assertEquals(placement, piecePlacement(settings, piece))
        }
        assertEquals("mode must not be changed by a piece write", base.iosV3Mode, settings.iosV3Mode)
        assertEquals("non-v3 fields must be preserved", base.enabled, settings.enabled)

        for (surface in IosV3PreviewSurface.entries) {
            assertEquals(
                "a piece write must not move a surface",
                IosV3SurfacePlacement(0, 0, 100),
                surfacePlacement(settings, surface)
            )
        }
    }

    @Test
    fun `surface and piece values clamp to the settings bounds`() {
        val high = withSurfacePlacement(
            DuoSettings(),
            IosV3PreviewSurface.HOME,
            IosV3SurfacePlacement(9_999, 9_999, 9_999)
        )
        assertEquals(IosV3SurfacePlacement(240, 240, 200), surfacePlacement(high, IosV3PreviewSurface.HOME))

        val low = withSurfacePlacement(
            DuoSettings(),
            IosV3PreviewSurface.HOME,
            IosV3SurfacePlacement(-9_999, -9_999, -9_999)
        )
        assertEquals(IosV3SurfacePlacement(-240, -240, 50), surfacePlacement(low, IosV3PreviewSurface.HOME))

        val pieceHigh = withPiecePlacement(
            DuoSettings(),
            IosV3PreviewPiece.WIFI,
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, 9_999, 9_999, 9_999)
        )
        assertEquals(
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, 240, 240, 200),
            piecePlacement(pieceHigh, IosV3PreviewPiece.WIFI)
        )

        // A value stored outside the bounds (e.g. hand-edited prefs) is clamped on read too.
        val raw = DuoSettings(iosV3QsX = 500, iosV3QsY = -500, iosV3QsScale = 1)
        assertEquals(IosV3SurfacePlacement(240, -240, 50), surfacePlacement(raw, IosV3PreviewSurface.QS))
    }

    @Test
    fun `reset keeps the mode and non-v3 fields and zeroes every surface and piece`() {
        var settings = base.copy(enabled = true, showPercent = false, iosMode = true)
        for ((surface, placement) in surfaceValues) {
            settings = withSurfacePlacement(settings, surface, placement)
        }
        for ((piece, placement) in pieceValues) {
            settings = withPiecePlacement(settings, piece, placement)
        }

        val reset = resetIosV3Placement(settings)

        assertEquals("the mode is not a placement", DuoPrefs.IOS_V3_ADVANCED, reset.iosV3Mode)
        assertEquals("non-v3 fields must survive a reset", settings.enabled, reset.enabled)
        assertEquals("non-v3 fields must survive a reset", settings.showPercent, reset.showPercent)
        assertEquals("non-v3 fields must survive a reset", settings.iosMode, reset.iosMode)

        for (surface in IosV3PreviewSurface.entries) {
            assertEquals(
                "surface $surface must return to the recommended position",
                IosV3SurfacePlacement(0, 0, 100),
                surfacePlacement(reset, surface)
            )
        }
        for (piece in IosV3PreviewPiece.entries) {
            assertEquals(
                "piece $piece must return to the recommended position",
                IosV3PiecePlacement(piece),
                piecePlacement(reset, piece)
            )
        }
    }

    @Test
    fun `two rapid edits on different surfaces merge from the latest settings`() {
        // R30 fix 4: the live preview applies every edit to its optimistic latest copy. A keyguard X
        // edit must not rewrite the home scale (the emulator wrote home_scale 100 back).
        var live = DuoSettings()
        live = withSurfaceEdit(live, IosV3PreviewSurface.HOME, scalePercent = 150)
        live = withSurfaceEdit(live, IosV3PreviewSurface.KEYGUARD, xDp = 16)

        assertEquals("home scale survives a keyguard X edit", 150, live.iosV3HomeScale)
        assertEquals(16, live.iosV3KeyguardX)

        live = withPieceEdit(live, IosV3PreviewPiece.WIFI, scalePercent = 120)
        live = withPieceEdit(live, IosV3PreviewPiece.CELL, xDp = -9)

        assertEquals("Wi-Fi scale survives a cell X edit", 120, live.iosV3WifiScale)
        assertEquals(-9, live.iosV3CellX)
    }

    @Test
    fun `recommended zone strictly contains the 100 percent block on all four sides`() {
        val blockLeft = 120f
        val blockTop = 24f
        val blockWidth = 96f
        val blockHeight = 20f

        val zone = iosV3RecommendedZone(blockLeft, blockTop, blockWidth, blockHeight)

        assertEquals(114f, zone.leftDp, 0.001f)
        assertEquals(18f, zone.topDp, 0.001f)
        assertEquals(108f, zone.widthDp, 0.001f)
        assertEquals(32f, zone.heightDp, 0.001f)

        assertTrue("zone starts left of the block", zone.leftDp < blockLeft)
        assertTrue("zone starts above the block", zone.topDp < blockTop)
        assertTrue(
            "zone ends right of the block",
            zone.leftDp + zone.widthDp > blockLeft + blockWidth
        )
        assertTrue(
            "zone ends below the block",
            zone.topDp + zone.heightDp > blockTop + blockHeight
        )
    }

    @Test
    fun `recommended zone stays non-negative for a zero or negative block size`() {
        val sizes = listOf(0f to 0f, -20f to -5f)
        for ((width, height) in sizes) {
            val zone = iosV3RecommendedZone(10f, 10f, width, height)
            assertTrue("zone width must be non-negative", zone.widthDp >= 0f)
            assertTrue("zone height must be non-negative", zone.heightDp >= 0f)
        }
    }

    @Test
    fun `recommended zone label sits below the zone, not over it`() {
        val blockTop = 24f
        val blockHeight = 20f
        val zone = iosV3RecommendedZone(120f, blockTop, 96f, blockHeight)
        val labelTop = iosV3ZoneLabelTopDp(blockTop, blockHeight)

        assertTrue("label is below the block", labelTop >= blockTop + blockHeight)
        assertTrue(
            "label is outside the zone fill",
            labelTop >= zone.topDp + zone.heightDp
        )
    }

    @Test
    fun `preview background lookup returns zero until the screenshots ship`() {
        for (surface in IosV3PreviewSurface.entries) {
            assertEquals(
                "no screenshot asset ships yet, so $surface must fall back to the placeholder",
                0,
                iosV3PreviewBackgroundRes(context, surface)
            )
        }
    }
}
