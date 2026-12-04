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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoPrefsBackupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun storeFile(): File =
        File(context.applicationInfo.dataDir, "shared_prefs/duo_settings.xml")

    /** @Before [clear] leaves an existing empty file; resetting and deleting makes this a first install. */
    private fun deleteStoreForAFreshInstall() {
        // DuoApp.onCreate opens the store before the test runs, so drop its in-memory copy first.
        ShadowContextImpl.reset()
        storeFile().delete()
    }

    @Before
    fun clear() {
        context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @Test
    fun `round trip restores both orientations and app keys`() {
        val portrait = DuoSettings(
            enabled = true,
            useRive = false,
            sizePercent = 150,
            offsetX = -12,
            hideOtherIcons = true,
            hiddenStockIcons = "alarm,battery",
            showInQs = false,
            burnInEnabled = true,
            iosV3Mode = DuoPrefs.IOS_V3_ADVANCED,
            iosV3HomeX = 12,
            iosV3BatteryScale = 150
        )
        val landscape = DuoSettings(
            enabled = false,
            sizePercent = 80,
            offsetX = -5,
            hideOtherIcons = false,
            hiddenStockIcons = "clock",
            burnInEnabled = false,
            iosV3Mode = DuoPrefs.IOS_V3_SIMPLE,
            iosV3HomeY = -7
        )
        DuoPrefs.write(context, portrait, DuoOrientation.PORTRAIT)
        DuoPrefs.write(context, landscape, DuoOrientation.LANDSCAPE)
        DuoPrefs.writeHideStockIcons(context, true)
        DuoPrefs.writeCheckUpdates(context, false)
        DuoPrefs.writeRootAllowed(context, true)
        DuoPrefs.writeDump(context, "DUMP")
        val revBefore = DuoPrefs.revision(context)

        val json = DuoPrefs.backupJson(context)

        // overwrite
        DuoPrefs.write(context, DuoSettings(enabled = false, sizePercent = 100), DuoOrientation.PORTRAIT)
        DuoPrefs.write(context, DuoSettings(enabled = true, sizePercent = 100), DuoOrientation.LANDSCAPE)
        DuoPrefs.writeHideStockIcons(context, false)
        DuoPrefs.writeCheckUpdates(context, true)

        val result = DuoPrefs.restoreJson(context, json)
        assertTrue(result.success)
        assertTrue(result.restored > 0)
        assertNull(result.error)

        val p = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        val l = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        assertEquals(true, p.enabled)
        assertEquals(false, p.useRive)
        assertEquals(150, p.sizePercent)
        assertEquals(-12, p.offsetX)
        assertEquals(true, p.hideOtherIcons)
        assertEquals("alarm,battery", p.hiddenStockIcons)
        assertEquals(false, p.showInQs)
        assertEquals(true, p.burnInEnabled)
        // The v3 placement columns are auto-included through PORTRAIT/LANDSCAPE_COLUMNS.
        assertEquals(DuoPrefs.IOS_V3_ADVANCED, p.iosV3Mode)
        assertEquals(12, p.iosV3HomeX)
        assertEquals(150, p.iosV3BatteryScale)

        assertEquals(false, l.enabled)
        assertEquals(80, l.sizePercent)
        assertEquals(-5, l.offsetX)
        assertEquals(false, l.hideOtherIcons)
        assertEquals("clock", l.hiddenStockIcons)
        assertEquals(false, l.burnInEnabled)
        assertEquals(DuoPrefs.IOS_V3_SIMPLE, l.iosV3Mode)
        assertEquals(-7, l.iosV3HomeY)

        assertTrue(DuoPrefs.hideStockIcons(context))
        assertFalse(DuoPrefs.checkUpdates(context))

        assertTrue(DuoPrefs.revision(context) > revBefore)
        assertTrue(DuoPrefs.rootAllowed(context))
        assertEquals("DUMP", DuoPrefs.dump(context))
    }

    @Test
    fun `an old backup with removed V2 keys restores and the keys are ignored`() {
        val json = """
            {"schema":"duo-settings/1","version":1,"exportedAt":1,"values":{
              "enabled":true,
              "ios_v3_beta":true,
              "land_ios_v3_beta":true,
              "ios_battery_offset":12,
              "ios_battery_scale":130,
              "land_ios_wifi_offset":-7,
              "ios_cell_scale":140,
              "sim_display":"dual",
              "hide_extras":false
            }}
        """.trimIndent()

        val result = DuoPrefs.restoreJson(context, json)

        assertTrue("an old backup must never fail on removed keys", result.success)
        assertNull(result.error)
        assertTrue(DuoPrefs.read(context, DuoOrientation.PORTRAIT).enabled)
        val store = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)
        val removed = listOf(
            DuoPrefs.COL_IOS_BATTERY_OFFSET, DuoPrefs.COL_IOS_BATTERY_SCALE,
            DuoPrefs.COL_IOS_WIFI_OFFSET, DuoPrefs.COL_IOS_WIFI_SCALE,
            DuoPrefs.COL_IOS_CELL_OFFSET, DuoPrefs.COL_IOS_CELL_SCALE,
            DuoPrefs.COL_SIM_DISPLAY, DuoPrefs.COL_HIDE_EXTRAS, DuoPrefs.COL_IOS_V3_BETA
        )
        for (key in removed) {
            assertFalse("$key must not be restored", store.contains(key))
            assertFalse(
                "${DuoPrefs.LAND_PREFIX}$key must not be restored",
                store.contains(DuoPrefs.LAND_PREFIX + key)
            )
        }
        // A new backup never writes those keys back either.
        val exported = DuoPrefs.backupJson(context)
        for (key in removed) {
            assertFalse("backup must not export $key", exported.contains("\"$key\""))
        }
    }

    @Test
    fun `old physical sizes in a backup remain valid and are not reset`() {
        val json = """{"schema":"duo-settings/1","version":1,"exportedAt":1,"values":{"size_percent":200,"land_size_percent":50,"landscape_set":true}}"""
        val result = DuoPrefs.restoreJson(context, json)
        assertTrue(result.success)
        assertEquals(200, DuoPrefs.read(context, DuoOrientation.PORTRAIT).sizePercent)
        assertEquals(50, DuoPrefs.read(context, DuoOrientation.LANDSCAPE).sizePercent)
    }

    @Test
    fun `restore clamps out of range values`() {
        val json = """{"schema":"duo-settings/1","version":1,"exportedAt":1,"values":{"enabled":true,"size_percent":999,"land_size_percent":50}}"""
        // Note: land_size_percent alone won't set landscape_set; but restore writes landscape anyway.
        val result = DuoPrefs.restoreJson(context, json)
        assertTrue(result.success)
        val p = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertEquals(DuoPrefs.MAX_SIZE, p.sizePercent)
        assertEquals(220, p.sizePercent)
    }

    @Test
    fun `backup of a fresh store carries the first-install defaults`() {
        deleteStoreForAFreshInstall()

        val json = DuoPrefs.backupJson(context)

        assertTrue("a fresh store backs up enabled=true", json.contains("\"enabled\":true"))
        assertTrue("a fresh store backs up the classic design", json.contains("\"design_style\":\"old\""))
    }

    @Test
    fun `restoring enabled false over a fresh store keeps it off`() {
        deleteStoreForAFreshInstall()
        val json = """{"schema":"duo-settings/1","version":1,"exportedAt":1,"values":{"enabled":false}}"""

        val result = DuoPrefs.restoreJson(context, json)

        assertTrue(result.success)
        assertFalse(DuoPrefs.read(context, DuoOrientation.PORTRAIT).enabled)
    }

    @Test
    fun `restoring without enabled over a fresh store leaves the seeded on`() {
        deleteStoreForAFreshInstall()
        val json = """{"schema":"duo-settings/1","version":1,"exportedAt":1,"values":{"size_percent":200}}"""

        val result = DuoPrefs.restoreJson(context, json)

        assertTrue(result.success)
        assertTrue(DuoPrefs.read(context, DuoOrientation.PORTRAIT).enabled)
    }

    @Test
    fun `restoring without enabled over an existing store missing it stays off`() {
        deleteStoreForAFreshInstall()
        context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit()
            .putString("last_status", "x")
            .commit()
        val json = """{"schema":"duo-settings/1","version":1,"exportedAt":1,"values":{"size_percent":200}}"""

        val result = DuoPrefs.restoreJson(context, json)

        assertTrue(result.success)
        assertFalse(DuoPrefs.read(context, DuoOrientation.PORTRAIT).enabled)
    }

}
