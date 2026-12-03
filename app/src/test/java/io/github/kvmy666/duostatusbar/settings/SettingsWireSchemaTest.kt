package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import android.content.res.Configuration
import android.database.MatrixCursor
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.DuoSettingsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContextImpl
import java.util.UUID

/**
 * The positional wire schema + opaque install id (R26 review R10/A5, `.pm/R26-REV-report.md`).
 *
 * Schema 2 fixes the anchors: the first 107 bridge values stay where an older module reads them, the two
 * metadata columns stay at 107/108, and the v3 portrait+landscape pairs start at 109. A newer
 * `wire_schema` must not be silently misread — the consumer ([DuoSettingsClient]) is responsible for
 * rejecting `wire_schema > WIRE_SCHEMA`, and a schema-1 reader sees schema 2 at index 107.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsWireSchemaTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetStoreAndInstallId() {
        ShadowContextImpl.reset()
        context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit().clear().commit()
        // An empty global is not a UUID, so [DuoPrefs.installId] ignores it and falls back to the store.
        Settings.Global.putString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID, "")
    }

    @Test
    fun `the column layout keeps the positional values and appends metadata last`() {
        assertEquals(157, DuoPrefs.COLUMNS.size)
        assertEquals(78, DuoPrefs.PORTRAIT_COLUMNS.size)
        assertEquals(77, DuoPrefs.LANDSCAPE_COLUMNS.size)
        // The provider metadata stays last (155/156); the bridge pins it at 107/108.
        assertEquals(DuoPrefs.COL_WIRE_SCHEMA, DuoPrefs.COLUMNS[155])
        assertEquals(DuoPrefs.COL_INSTALL_ID, DuoPrefs.COLUMNS[156])
        // Metadata is not a per-orientation setting: it must never leak into the portrait/landscape lists.
        assertFalse(DuoPrefs.PORTRAIT_COLUMNS.contains(DuoPrefs.COL_WIRE_SCHEMA))
        assertFalse(DuoPrefs.PORTRAIT_COLUMNS.contains(DuoPrefs.COL_INSTALL_ID))
        assertFalse(DuoPrefs.LANDSCAPE_COLUMNS.contains(DuoPrefs.COL_WIRE_SCHEMA))
        assertFalse(DuoPrefs.LANDSCAPE_COLUMNS.contains(DuoPrefs.COL_INSTALL_ID))
    }

    @Test
    fun `rowFor appends the schema and install id after the landscape tail`() {
        val row = DuoSettingsProvider.rowFor(DuoSettings(), 1L)
        assertEquals(DuoPrefs.COLUMNS.size, row.size)
        assertEquals(DuoPrefs.WIRE_SCHEMA, row[row.lastIndex - 1])
        assertEquals("", row[row.lastIndex])

        val explicit = DuoSettingsProvider.rowFor(
            DuoSettings(),
            1L,
            wireSchema = 7,
            installId = "abc"
        )
        assertEquals(7, explicit[explicit.lastIndex - 1])
        assertEquals("abc", explicit[explicit.lastIndex])
    }

    @Test
    fun `bridge layout keeps the 107 anchors, pins metadata, then appends v3 pairs`() {
        assertEquals(157, DuoPrefs.BRIDGE_COLUMNS.size)
        assertEquals(DuoPrefs.COL_ENABLED, DuoPrefs.BRIDGE_COLUMNS[0])
        assertEquals(DuoPrefs.COL_IOS_MODE, DuoPrefs.BRIDGE_COLUMNS[44])
        assertEquals(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, DuoPrefs.BRIDGE_COLUMNS[45])
        // 89 is the portrait battery offset that starts the R2 portrait tail; its landscape copy is at 96.
        assertEquals(DuoPrefs.COL_IOS_BATTERY_OFFSET, DuoPrefs.BRIDGE_COLUMNS[89])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_BATTERY_OFFSET,
            DuoPrefs.BRIDGE_COLUMNS[96]
        )
        assertEquals(DuoPrefs.COL_IOS_PERCENT_INSIDE, DuoPrefs.BRIDGE_COLUMNS[103])
        assertEquals(DuoPrefs.COL_HIDE_EXTRAS, DuoPrefs.BRIDGE_COLUMNS[105])
        assertEquals(DuoPrefs.COL_WIRE_SCHEMA, DuoPrefs.BRIDGE_COLUMNS[107])
        assertEquals(DuoPrefs.COL_INSTALL_ID, DuoPrefs.BRIDGE_COLUMNS[108])
        // The v3 portrait+landscape pairs start after the metadata.
        assertEquals(DuoPrefs.COL_IOS_V3_MODE, DuoPrefs.BRIDGE_COLUMNS[109])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_MODE,
            DuoPrefs.BRIDGE_COLUMNS[110]
        )
        assertEquals(DuoPrefs.COL_IOS_V3_BATTERY_SCALE, DuoPrefs.BRIDGE_COLUMNS[151])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BATTERY_SCALE,
            DuoPrefs.BRIDGE_COLUMNS[152]
        )
        assertEquals(DuoPrefs.COL_IOS_V3_BETA, DuoPrefs.BRIDGE_COLUMNS[153])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_V3_BETA,
            DuoPrefs.BRIDGE_COLUMNS[154]
        )
        // R31 appends the pull-trace pair after the beta pair; the old anchors above do not move.
        assertEquals(DuoPrefs.COL_V3_PULL_TRACE, DuoPrefs.BRIDGE_COLUMNS[155])
        assertEquals(
            DuoPrefs.LAND_PREFIX + DuoPrefs.COL_V3_PULL_TRACE,
            DuoPrefs.BRIDGE_COLUMNS[156]
        )
    }

    @Test
    fun `an old 107-value bridge push maps by name and leaves the metadata absent`() {
        val portrait = DuoSettings(enabled = true, sizePercent = 130, offsetX = -7)
        val landscape = DuoSettings(enabled = false, sizePercent = 170, offsetX = -22)

        val push = DuoSettingsProvider.bridgeRowFor(portrait, 42L, landscape).take(107)
        assertEquals(107, push.size)
        assertEquals(109, DuoSettingsClient.bridgeColumnCount(157, 109))

        val row = DuoSettingsClient.bridgeValuesToRow(push)
        assertEquals(DuoPrefs.COLUMNS.size, row.size)
        assertNull(
            "an old push carries no wire schema",
            row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_WIRE_SCHEMA)]
        )
        assertNull(
            "an old push carries no install id",
            row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_INSTALL_ID)]
        )

        val cursor = MatrixCursor(DuoPrefs.COLUMNS).apply { addRow(row) }
        cursor.moveToFirst()
        val read = DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
        assertEquals(130, read.sizePercent)
        assertEquals(-7, read.offsetX)
        assertEquals(42L, read.revision)
    }

    @Test
    fun `a provider row without the metadata columns still parses the core settings`() {
        val settings = DuoSettings(enabled = true, sizePercent = 123, offsetX = -9, iosMode = true)
        val full = DuoSettingsProvider.rowFor(settings, 7L)
        // Simulates an older app: the two appended metadata columns are simply not there.
        val columns = DuoPrefs.COLUMNS.dropLast(2).toTypedArray()
        val values = full.dropLast(2).toTypedArray()
        val cursor = MatrixCursor(columns).apply { addRow(values) }
        cursor.moveToFirst()

        val read = DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
        assertTrue(read.enabled)
        assertEquals(123, read.sizePercent)
        assertEquals(-9, read.offsetX)
        assertTrue(read.iosMode)
        assertEquals(7L, read.revision)
    }

    @Test
    fun `a reordered column list with the same values reads by name`() {
        val settings = DuoSettings(enabled = true, sizePercent = 123, offsetX = -9, iosMode = true)
        val row = DuoSettingsProvider.rowFor(settings, 7L)
        // A cursor hands columns and values together; parsing is by name, so a different order is fine.
        val columns = DuoPrefs.COLUMNS.reversedArray()
        val values = columns.map { DuoPrefs.COLUMNS.indexOf(it) }.map { row[it] }.toTypedArray()
        val cursor = MatrixCursor(columns).apply { addRow(values) }
        cursor.moveToFirst()

        val read = DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
        assertTrue(read.enabled)
        assertEquals(123, read.sizePercent)
        assertEquals(-9, read.offsetX)
        assertTrue(read.iosMode)
        assertEquals(7L, read.revision)
    }

    @Test
    fun `install id is stable and has the uuid shape`() {
        val first = DuoPrefs.installId(context)
        val second = DuoPrefs.installId(context)
        assertEquals(first, second)
        assertTrue(first, UUID_SHAPE.matches(first))
        assertEquals(first, UUID.fromString(first).toString())
    }

    @Test
    fun `a pre-seeded global install id wins`() {
        val seeded = UUID.randomUUID().toString()
        Settings.Global.putString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID, seeded)
        assertEquals(seeded, DuoPrefs.installId(context))
    }

    @Test
    fun `a junk global install id is ignored and not overwritten`() {
        Settings.Global.putString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID, "not-a-uuid")
        val generated = DuoPrefs.installId(context)
        assertNotEquals("not-a-uuid", generated)
        assertTrue(UUID_SHAPE.matches(generated))
        // The app cannot write Settings.Global, so the junk value stays; only the local copy is valid.
        assertEquals(
            "not-a-uuid",
            Settings.Global.getString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID)
        )
    }

    @Test
    fun `install id is not exported by a backup and does not bump the revision`() {
        val revisionBefore = DuoPrefs.revision(context)
        val id = DuoPrefs.installId(context)
        val json = DuoPrefs.backupJson(context)

        assertFalse("the install id must never be exported", json.contains(id))
        assertFalse("no install_id key may reach a backup", json.contains(DuoPrefs.COL_INSTALL_ID))
        assertEquals("generating an id is not user activity", revisionBefore, DuoPrefs.revision(context))
        // Still the same id on the next read: it was persisted locally.
        assertEquals(id, DuoPrefs.installId(context))
    }

    @Test
    fun `bridge extras use the wire column names`() {
        assertEquals(DuoPrefs.COL_WIRE_SCHEMA, SettingsBridge.EXTRA_WIRE_SCHEMA)
        assertEquals(DuoPrefs.COL_INSTALL_ID, SettingsBridge.EXTRA_INSTALL_ID)
    }

    private companion object {
        val UUID_SHAPE =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
