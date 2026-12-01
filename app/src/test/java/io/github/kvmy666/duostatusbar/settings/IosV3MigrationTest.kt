package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import java.io.File

/**
 * R29 migration: an existing install's legacy iOS sliders become advanced-mode values; a brand-new
 * install starts in simple mode. The one-shot marker is private (never a column, never exported); the
 * migration must not bump the revision, record history or broadcast.
 *
 * The pinning test runs at the owner's 1272 px width and density 3.0 (w424dp-h800dp-xxhdpi), so the
 * legacy "percent of the glyph's drawn ink width" mapping can be checked as an integer dp:
 *
 *   unit     = 1272 px * IosSlotLayout.UNIT_PER_SCREEN_WIDTH(0.03489) / 100 = 0.4438 px/unit
 *   battery  ink width = IosGeometry.inkBox(BATTERY).width                     = 207.2 units
 *   inkPx    = 207.2 * 0.4438 * (scale 100 / 100)                             = 91.96 px
 *   dxPx     = 91.96 * (offset 10 / 100)                                      = 9.196 px
 *   dxDp     = 9.196 / density(3.0)                                           = 3.065 -> 3 dp
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w424dp-h800dp-xxhdpi")
class IosV3MigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun storeFile(): File =
        File(context.applicationInfo.dataDir, "shared_prefs/duo_settings.xml")

    private fun deleteStore() {
        // DuoApp.onCreate opens the store before the test runs; drop the cache so the file state wins.
        ShadowContextImpl.reset()
        storeFile().delete()
    }

    /** Create a pre-existing store; the file must exist before [DuoPrefs] is first called. */
    private fun existingStore(values: Map<String, Any?>, landscapeSet: Boolean = false) {
        deleteStore()
        val editor = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit()
        if (landscapeSet) editor.putBoolean("landscape_set", true)
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                null -> editor.remove(key)
            }
        }
        editor.commit()
        assertTrue("the helper must create a real prefs file", storeFile().exists())
    }

    @Before
    fun reset() {
        deleteStore()
    }

    @Test
    fun `a brand-new install starts in simple mode with default placement`() {
        val settings = DuoPrefs.read(context, DuoOrientation.PORTRAIT)

        assertEquals(DuoPrefs.IOS_V3_SIMPLE, settings.iosV3Mode)
        assertEquals(0, settings.iosV3HomeX)
        assertEquals(0, settings.iosV3HomeY)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, settings.iosV3HomeScale)
        assertEquals(0, settings.iosV3CellX)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, settings.iosV3CellScale)
        assertEquals(0, settings.iosV3BatteryX)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, settings.iosV3BatteryScale)

        val p = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)
        assertTrue("the one-shot marker must be written", p.getBoolean(IosV3Migration.KEY_MIGRATED, false))
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, p.getString(DuoPrefs.COL_IOS_V3_MODE, null))
    }

    @Test
    fun `an existing install migrates to advanced mode with the pinned legacy mapping`() {
        existingStore(
            mapOf(
                DuoPrefs.COL_IOS_BATTERY_OFFSET to 10,
                DuoPrefs.COL_IOS_BATTERY_SCALE to 100,
                DuoPrefs.COL_IOS_WIFI_OFFSET to 10,
                DuoPrefs.COL_IOS_WIFI_SCALE to 100,
                DuoPrefs.COL_IOS_CELL_OFFSET to -10,
                DuoPrefs.COL_IOS_CELL_SCALE to 100
            )
        )

        val settings = DuoPrefs.read(context, DuoOrientation.PORTRAIT)

        assertEquals(DuoPrefs.IOS_V3_ADVANCED, settings.iosV3Mode)
        // Battery: 10 % of 91.96 px = 9.196 px / 3 = 3.065 -> 3 dp (arithmetic in the class KDoc).
        assertEquals(3, settings.iosV3BatteryX)
        assertEquals(0, settings.iosV3BatteryY)
        assertEquals(100, settings.iosV3BatteryScale)
        // Wi-Fi ink width is 128.809 units: 128.809 * 0.4438 * 0.10 / 3 = 1.906 -> 2 dp.
        assertEquals(2, settings.iosV3WifiX)
        // Cell ink width is 142.9 units: 142.9 * 0.4438 * (-0.10) / 3 = -2.114 -> -2 dp (negative).
        assertEquals(-2, settings.iosV3CellX)
        // The per-surface block and Y stay at the recommended seat.
        assertEquals(0, settings.iosV3HomeX)
        assertEquals(0, settings.iosV3HomeY)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, settings.iosV3HomeScale)
        assertEquals(DuoPrefs.DEFAULT_IOS_V3_SCALE, settings.iosV3ShadeScale)
        assertEquals(0, settings.iosV3QsX)
    }

    @Test
    fun `a legacy scale of 150 migrates to an advanced piece scale of 150`() {
        existingStore(
            mapOf(
                DuoPrefs.COL_IOS_BATTERY_OFFSET to 10,
                DuoPrefs.COL_IOS_BATTERY_SCALE to 150
            )
        )

        val settings = DuoPrefs.read(context, DuoOrientation.PORTRAIT)

        assertEquals(150, settings.iosV3BatteryScale)
        // Same formula at scale 1.5: 91.96 * 1.5 * 0.10 / 3 = 4.598 -> 5 dp.
        assertEquals(5, settings.iosV3BatteryX)
    }

    @Test
    fun `migration is one-shot and is not user activity`() {
        existingStore(
            mapOf(
                DuoPrefs.COL_IOS_BATTERY_OFFSET to 10,
                DuoPrefs.COL_IOS_BATTERY_SCALE to 100
            )
        )

        val first = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertEquals(3, first.iosV3BatteryX)
        val p = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)
        val snapshot = HashMap(p.all)
        assertTrue(p.getBoolean(IosV3Migration.KEY_MIGRATED, false))

        val second = DuoPrefs.read(context, DuoOrientation.PORTRAIT)

        assertEquals(first.iosV3Mode, second.iosV3Mode)
        assertEquals(first.iosV3BatteryX, second.iosV3BatteryX)
        assertEquals("the second read must not rewrite the store", snapshot, p.all)
        assertEquals("migration is not user activity", 0L, DuoPrefs.revision(context))
        assertNull("migration must not record settings history", SettingsHistory.read(context))
        assertFalse("the marker is never a settings column", DuoPrefs.PORTRAIT_COLUMNS.contains(IosV3Migration.KEY_MIGRATED))
        assertFalse(
            "the marker is never exported by a backup",
            DuoPrefs.backupJson(context).contains(IosV3Migration.KEY_MIGRATED)
        )
    }

    @Test
    fun `landscape migrates its own legacy values when it was already saved`() {
        existingStore(
            mapOf(
                DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_BATTERY_OFFSET to 10,
                DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_BATTERY_SCALE to 100
            ),
            landscapeSet = true
        )

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)

        assertEquals(0, portrait.iosV3BatteryX)
        assertEquals(DuoPrefs.IOS_V3_ADVANCED, landscape.iosV3Mode)
        // Landscape screen = max(1272, 2400) = 2400 px:
        // unit = 2400 * 0.03489 / 100 = 0.83736; 207.2 * 0.83736 * 0.10 / 3 = 5.783 -> 6 dp.
        assertEquals(6, landscape.iosV3BatteryX)
        val p = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)
        assertTrue(p.contains(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_MODE))
        assertTrue(p.contains(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BATTERY_X))
    }

    @Test
    fun `landscape that was never saved keeps the portrait fallback and writes no land v3 keys`() {
        existingStore(
            mapOf(
                DuoPrefs.COL_IOS_BATTERY_OFFSET to 10,
                DuoPrefs.COL_IOS_BATTERY_SCALE to 100
            )
        )

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertEquals(3, portrait.iosV3BatteryX)

        val p = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)
        assertFalse(p.contains(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_MODE))
        assertFalse(p.contains(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_HOME_X))

        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        assertEquals(DuoPrefs.IOS_V3_ADVANCED, landscape.iosV3Mode)
        assertEquals(3, landscape.iosV3BatteryX)
    }
}
