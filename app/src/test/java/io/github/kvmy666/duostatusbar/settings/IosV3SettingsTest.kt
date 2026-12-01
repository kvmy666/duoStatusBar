package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import android.content.res.Configuration
import android.database.MatrixCursor
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.DuoSettingsClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContextImpl

/**
 * R29 iOS v3 placement model: mode + per-surface block placement + advanced per-piece placement.
 *
 * The positional wire is append-only. The pre-v3 bridge anchors (indices 0..106), the wire schema
 * (107) and the install id (108) must not move; the 23 v3 columns are appended as portrait+landscape
 * pairs from index 109. [DuoSettingsProvider.rowFor] keeps the provider order, so its metadata stays
 * last at 153/154 while the bridge metadata is fixed at 107/108.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3SettingsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The 23 v3 portrait names in the spec's field order, after [DuoPrefs.COL_HIDE_EXTRAS]. */
    private val v3Tail = listOf(
        DuoPrefs.COL_IOS_V3_MODE,
        DuoPrefs.COL_IOS_V3_HOME_X, DuoPrefs.COL_IOS_V3_HOME_Y, DuoPrefs.COL_IOS_V3_HOME_SCALE,
        DuoPrefs.COL_IOS_V3_KEYGUARD_X, DuoPrefs.COL_IOS_V3_KEYGUARD_Y, DuoPrefs.COL_IOS_V3_KEYGUARD_SCALE,
        DuoPrefs.COL_IOS_V3_SHADE_X, DuoPrefs.COL_IOS_V3_SHADE_Y, DuoPrefs.COL_IOS_V3_SHADE_SCALE,
        DuoPrefs.COL_IOS_V3_QS_X, DuoPrefs.COL_IOS_V3_QS_Y, DuoPrefs.COL_IOS_V3_QS_SCALE,
        DuoPrefs.COL_IOS_V3_CELL_X, DuoPrefs.COL_IOS_V3_CELL_Y, DuoPrefs.COL_IOS_V3_CELL_SCALE,
        DuoPrefs.COL_IOS_V3_WIFI_X, DuoPrefs.COL_IOS_V3_WIFI_Y, DuoPrefs.COL_IOS_V3_WIFI_SCALE,
        DuoPrefs.COL_IOS_V3_BATTERY_X, DuoPrefs.COL_IOS_V3_BATTERY_Y, DuoPrefs.COL_IOS_V3_BATTERY_SCALE,
        DuoPrefs.COL_IOS_V3_BETA
    )

    @Before
    fun clearStore() {
        ShadowContextImpl.reset()
        context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `defaults are simple mode with every offset zero and every scale one hundred`() {
        val defaults = DuoSettings()
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, defaults.iosV3Mode)
        assertEquals(0, defaults.iosV3HomeX)
        assertEquals(0, defaults.iosV3HomeY)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3HomeScale)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3KeyguardScale)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3ShadeScale)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3QsScale)
        assertEquals(0, defaults.iosV3CellX)
        assertEquals(0, defaults.iosV3CellY)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3CellScale)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3WifiScale)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, defaults.iosV3BatteryScale)
        assertFalse(defaults.iosV3Beta)

        // The provider row is independent of ModuleSettings; assert it directly.
        val row = DuoSettingsProvider.rowFor(DuoSettings(), revision = 1L)
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_MODE)])
        for (name in v3Tail.drop(1)) {
            val expected = if (name.endsWith("_scale")) DuoPrefs.DEFAULT_IOS_V3_SCALE else 0
            assertEquals(expected, row[DuoPrefs.COLUMNS.indexOf(name)])
        }
        assertEquals(0, row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_BETA)])
    }

    @Test
    fun `the beta opt-in round trips through prefs and both rows carry it`() {
        DuoPrefs.write(context, DuoSettings(iosV3Beta = true), DuoOrientation.PORTRAIT)
        DuoPrefs.write(context, DuoSettings(iosV3Beta = false), DuoOrientation.LANDSCAPE)

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        assertTrue(portrait.iosV3Beta)
        assertFalse(landscape.iosV3Beta)

        val provider = DuoSettingsProvider.rowFor(portrait, 1L, landscape)
        assertEquals(1, provider[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_BETA)])
        assertEquals(
            0,
            provider[DuoPrefs.COLUMNS.indexOf(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BETA)]
        )

        val bridge = DuoSettingsProvider.bridgeRowFor(portrait, 1L, landscape)
        assertEquals(1, bridge[153])
        assertEquals(0, bridge[154])
    }

    @Test
    fun `landscape without its own beta key reads the portrait value`() {
        DuoPrefs.write(context, DuoSettings(iosV3Beta = true), DuoOrientation.PORTRAIT)
        DuoPrefs.write(context, DuoSettings(iosV3Beta = false), DuoOrientation.LANDSCAPE)
        // A landscape row saved before the beta column existed: the key is absent, portrait is the fallback.
        context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit()
            .remove(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BETA)
            .commit()

        assertTrue(DuoPrefs.read(context, DuoOrientation.LANDSCAPE).iosV3Beta)
    }

    @Test
    fun `an older 153-value schema-2 push leaves beta off and a 155-value row round trips`() {
        val full = DuoSettingsProvider.bridgeRowFor(
            DuoSettings(iosV3Beta = true),
            9L,
            DuoSettings(iosV3Beta = false),
            installId = "install"
        )
        assertEquals(155, full.size)
        assertEquals(1, full[153])
        assertEquals(0, full[154])

        // A 153-value push predates the beta pair: mapping by name leaves it absent (default off).
        val oldPush = full.take(153)
        val oldRow = DuoSettingsClient.bridgeValuesToRow(oldPush)
        assertNull(oldRow[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_BETA)])

        // A 155-value row round trips the beta pair into the provider-order row by name.
        val newRow = DuoSettingsClient.bridgeValuesToRow(full.toList())
        assertEquals(1, newRow[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_BETA)])
        assertEquals(
            0,
            newRow[DuoPrefs.COLUMNS.indexOf(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BETA)]
        )
        val cursor = MatrixCursor(DuoPrefs.COLUMNS).apply { addRow(newRow) }
        cursor.moveToFirst()
        assertEquals(9L, DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT).revision)
    }

    @Test
    fun `read and write round trip and clamp a surface and a piece`() {
        DuoPrefs.write(
            context,
            DuoSettings(
                iosV3Mode = "not-a-mode",
                iosV3HomeX = -999,
                iosV3HomeY = 999,
                iosV3HomeScale = 1,
                iosV3CellX = 999,
                iosV3CellScale = 999
            ),
            DuoOrientation.PORTRAIT
        )

        val read = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, read.iosV3Mode)
        assertEquals(DuoPrefs.MIN_IOS_V3_OFFSET_DP, read.iosV3HomeX)
        assertEquals(DuoPrefs.MAX_IOS_V3_OFFSET_DP, read.iosV3HomeY)
        assertEquals(DuoPrefs.MIN_IOS_V3_SCALE, read.iosV3HomeScale)
        assertEquals(DuoPrefs.MAX_IOS_V3_OFFSET_DP, read.iosV3CellX)
        assertEquals(DuoPrefs.MAX_IOS_V3_SCALE, read.iosV3CellScale)
    }

    @Test
    fun `the provider row is 155 columns with 77 portrait 76 landscape and metadata last`() {
        val row = DuoSettingsProvider.rowFor(DuoSettings(), 1L)
        assertEquals(155, DuoPrefs.COLUMNS.size)
        assertEquals(77, DuoPrefs.PORTRAIT_COLUMNS.size)
        assertEquals(76, DuoPrefs.LANDSCAPE_COLUMNS.size)
        assertEquals(DuoPrefs.COLUMNS.size, row.size)

        // Provider metadata stays last (153/154); bridge metadata is fixed at 107/108.
        assertEquals(DuoPrefs.COL_WIRE_SCHEMA, DuoPrefs.COLUMNS[153])
        assertEquals(DuoPrefs.COL_INSTALL_ID, DuoPrefs.COLUMNS[154])
        assertEquals(DuoPrefs.WIRE_SCHEMA, row[153])
        assertEquals("", row[154])

        // v3 starts at portrait index 54, exactly where the pre-v3 portrait list ended.
        assertEquals(54, DuoPrefs.V3_PORTRAIT_START)
        assertEquals(DuoPrefs.COL_IOS_V3_MODE, DuoPrefs.PORTRAIT_COLUMNS[54])
        assertEquals(v3Tail, DuoPrefs.PORTRAIT_COLUMNS.drop(54).toList())
        assertEquals(
            v3Tail.map { DuoPrefs.LAND_PREFIX + it },
            DuoPrefs.LANDSCAPE_COLUMNS.drop(53).toList()
        )
    }

    @Test
    fun `the bridge row keeps the old anchors and appends the v3 pairs after metadata`() {
        val portrait = DuoSettings(
            enabled = true,
            sizePercent = 130,
            offsetX = -7,
            iosBatteryOffset = 11,
            iosV3Mode = DuoPrefs.IOS_V3_ADVANCED,
            iosV3HomeX = 12,
            iosV3HomeY = -9,
            iosV3HomeScale = 110,
            iosV3CellX = -5,
            iosV3CellScale = 90
        )
        val landscape = DuoSettings(
            enabled = false,
            sizePercent = 170,
            offsetX = -22,
            iosBatteryOffset = -12,
            iosV3Mode = DuoPrefs.IOS_V3_SIMPLE,
            iosV3HomeX = -3,
            iosV3HomeY = 4,
            iosV3HomeScale = 95
        )
        val bridge = DuoSettingsProvider.bridgeRowFor(portrait, 42L, landscape, installId = "abc")

        assertEquals(155, bridge.size)
        // Pre-v3 anchors do not move.
        assertEquals(DuoPrefs.COL_ENABLED, DuoPrefs.BRIDGE_COLUMNS[0])
        assertEquals(DuoPrefs.COL_IOS_MODE, DuoPrefs.BRIDGE_COLUMNS[44])
        assertEquals(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, DuoPrefs.BRIDGE_COLUMNS[45])
        assertEquals(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, DuoPrefs.BRIDGE_COLUMNS[88])
        assertEquals(DuoPrefs.COL_IOS_BATTERY_OFFSET, DuoPrefs.BRIDGE_COLUMNS[89])
        assertEquals(DuoPrefs.COL_IOS_PERCENT_INSIDE, DuoPrefs.BRIDGE_COLUMNS[103])
        assertEquals(DuoPrefs.COL_HIDE_EXTRAS, DuoPrefs.BRIDGE_COLUMNS[105])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_HIDE_EXTRAS,
            DuoPrefs.BRIDGE_COLUMNS[106]
        )
        assertEquals(11, bridge[89])
        assertEquals(-12, bridge[96])
        assertEquals(1, bridge[105])
        assertEquals(1, bridge[106])

        // Wire metadata is fixed in the middle: 107/108.
        assertEquals(DuoPrefs.COL_WIRE_SCHEMA, DuoPrefs.BRIDGE_COLUMNS[107])
        assertEquals(DuoPrefs.COL_INSTALL_ID, DuoPrefs.BRIDGE_COLUMNS[108])
        assertEquals(DuoPrefs.WIRE_SCHEMA, bridge[107])
        assertEquals(2, bridge[107])
        assertEquals("abc", bridge[108])

        // The 23 portrait+landscape v3 pairs start at 109 and end with the beta pair at 153/154.
        assertEquals(DuoPrefs.COL_IOS_V3_BETA, DuoPrefs.BRIDGE_COLUMNS[153])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BETA,
            DuoPrefs.BRIDGE_COLUMNS[154]
        )
        assertEquals(DuoPrefs.COL_IOS_V3_MODE, DuoPrefs.BRIDGE_COLUMNS[109])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_MODE,
            DuoPrefs.BRIDGE_COLUMNS[110]
        )
        assertEquals(DuoPrefs.COL_IOS_V3_HOME_X, DuoPrefs.BRIDGE_COLUMNS[111])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_HOME_X,
            DuoPrefs.BRIDGE_COLUMNS[112]
        )
        assertEquals(DuoPrefs.IOS_V3_ADVANCED, bridge[109])
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, bridge[110])
        assertEquals(12, bridge[111])
        assertEquals(-3, bridge[112])
        assertEquals(-9, bridge[113])
        assertEquals(4, bridge[114])
        assertEquals(110, bridge[115])
        assertEquals(95, bridge[116])
    }

    @Test
    fun `the first 107 bridge names are the pre-v3 layout in the old order`() {
        // Rebuild the pre-v3 bridge exactly as the old code did, from the first 54 portrait / 53
        // landscape columns. If this ever diverges, an older module reads a new value as an old one.
        val portrait = DuoPrefs.PORTRAIT_COLUMNS.take(54)
        val landscape = DuoPrefs.LANDSCAPE_COLUMNS.take(53)
        val expected = (
            portrait.take(DuoPrefs.LEGACY_PORTRAIT_COUNT) +
                landscape.take(DuoPrefs.LEGACY_LANDSCAPE_COUNT) +
                portrait.slice(
                    DuoPrefs.LEGACY_PORTRAIT_COUNT until
                        (DuoPrefs.LEGACY_PORTRAIT_COUNT + DuoPrefs.R2_TAIL_COUNT)
                ) +
                landscape.slice(
                    DuoPrefs.LEGACY_LANDSCAPE_COUNT until
                        (DuoPrefs.LEGACY_LANDSCAPE_COUNT + DuoPrefs.R2_TAIL_COUNT)
                ) +
                portrait.drop(DuoPrefs.LEGACY_PORTRAIT_COUNT + DuoPrefs.R2_TAIL_COUNT)
                    .zip(landscape.drop(DuoPrefs.LEGACY_LANDSCAPE_COUNT + DuoPrefs.R2_TAIL_COUNT))
                    .flatMap { (p, l) -> listOf(p, l) }
            ).toTypedArray()
        assertEquals(107, expected.size)
        assertArrayEquals(expected, DuoPrefs.BRIDGE_COLUMNS.copyOfRange(0, 107))
        assertEquals(DuoPrefs.COL_WIRE_SCHEMA, DuoPrefs.BRIDGE_COLUMNS[107])
        assertEquals(DuoPrefs.COL_INSTALL_ID, DuoPrefs.BRIDGE_COLUMNS[108])
    }

    @Test
    fun `an old 109-column module rejects the new push instead of misreading it`() {
        val bridge = DuoSettingsProvider.bridgeRowFor(
            DuoSettings(enabled = true, sizePercent = 130),
            42L,
            installId = "install-under-test"
        )
        val oldView = bridge.take(109)
        assertEquals(109, oldView.size)
        assertEquals(2, oldView[107])
        assertEquals("install-under-test", oldView[108])
        assertEquals(true, oldModuleRejects(oldView))
    }

    @Test
    fun `a new reader on an old 109-value schema-1 push keeps legacy values and v3 defaults`() {
        val bridge = DuoSettingsProvider.bridgeRowFor(
            DuoSettings(enabled = true, sizePercent = 130, offsetX = -7),
            42L,
            installId = "old-install"
        )
        // A pre-v3 app's 109-value push had the same layout with WIRE_SCHEMA = 1.
        val oldPush = bridge.take(109).toMutableList()
        oldPush[107] = 1

        val row = DuoSettingsClient.bridgeValuesToRow(oldPush)
        // The old push carries no v3 names at all.
        assertNull(row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_MODE)])
        assertNull(row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_BATTERY_X)])

        val read = DuoSettingsClient.fromCursor(
            MatrixCursor(DuoPrefs.COLUMNS).apply { addRow(row) }.also { it.moveToFirst() },
            Configuration.ORIENTATION_PORTRAIT
        )
        assertEquals(130, read.sizePercent)
        assertEquals(-7, read.offsetX)
        assertEquals(42L, read.revision)
        // The v3 settings are absent and would take their defaults; the client does not parse them yet.
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, DuoSettings().iosV3Mode)
    }

    /** What a pre-v3 module does: it only understands schema 1, so a 2 at index 107 is rejected. */
    private fun oldModuleRejects(values: List<Any?>): Boolean = (values[107] as Int) > 1
}
