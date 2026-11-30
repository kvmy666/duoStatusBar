package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.rom.RomMarkers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.zip.ZipFile

/**
 * R25 L3-2: the app environment and the ZIP manifest must agree with the module.
 *
 * The 103421 report printed `rom adapter: aosp (measured=false)` in the app environment while the
 * module dump said `id=coloros` (`.pm/evidence/u1130/duo-report-20261130-103421/diagnostics.txt:49`
 * vs `:72`). The app process cannot always repeat the module's probe, so the report prefers the id the
 * module already wrote into the dump. With no dump, the local adapter is still the only fact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RomAppModuleAgreementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The ZIP name is stamped to the second; clear this class's own reports so tests cannot collide. */
    @Before
    fun clearOldReports() {
        context.getExternalFilesDir("diagnostics")
            ?.listFiles { f -> f.isFile && f.name.startsWith("duo-report-") }
            ?.forEach { it.delete() }
    }

    /** A short real-shaped dump: the app line first, then the module's block form. */
    private val colorosDump = """
        Duo Status Bar diagnostic dump
        version: 2.1.7 (code 117, debug=false)
        rom adapter: aosp (measured=false)
        build:
          MANUFACTURER=realme BRAND=realme MODEL=RMX3301
          DEVICE=RED8ACL1 PRODUCT=RMX3301EEA
          DISPLAY=RMX3301_15.0.0.1410(EX01)
          SDK_INT=35 RELEASE=15
        rom adapter:
          id=coloros label=ColorOS / realme / OPPO (unverified) marker=class:com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView
          systemUiPackage=com.android.systemui
          notes=family=oplus via marker class:StatBatteryMeterView (unverified)
          rom family: id=coloros marker=class:StatBatteryMeterView score=83
    """.trimIndent()

    private fun localAdapter(id: String) = RomAdapter(
        id = id,
        label = "test",
        systemUiPackage = "com.android.systemui",
        containerIds = listOf("system_icons"),
        batteryId = "battery",
        notes = "test"
    )

    @Test
    fun `moduleAdapterId parses the module block, not the app line`() {
        assertEquals("coloros", moduleAdapterId(colorosDump))
        assertNull(
            "the inline app line is not the module block",
            moduleAdapterId("rom adapter: aosp (measured=false)")
        )
    }

    @Test
    fun `moduleAdapterMarker parses the marker on the module id line`() {
        assertEquals(
            "class:com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView",
            moduleAdapterMarker(colorosDump)
        )
        assertNull(
            "the app line carries no module marker",
            moduleAdapterMarker("rom adapter: aosp (measured=false)")
        )
    }

    @Test
    fun `reportAdapterId prefers the module id and falls back to local`() {
        val local = localAdapter("aosp")
        assertEquals("coloros", reportAdapterId(local, colorosDump))
        assertEquals("aosp", reportAdapterId(local, ""))
        assertEquals("unknown", reportAdapterId(null, ""))
    }

    @Test
    fun `appEnvironment prints the module id when the dump has one`() {
        val environment = appEnvironment(context, colorosDump)
        assertTrue(
            "the module id must win: $environment",
            environment.contains("rom adapter: coloros (measured=")
        )
        assertFalse(
            "the app must not keep printing its own aosp line",
            environment.contains("rom adapter: aosp")
        )
        assertTrue(
            "the module marker must travel with the module id: $environment",
            environment.contains(
                ", marker=class:com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView)"
            )
        )
    }

    @Test
    fun `appEnvironment falls back to the local adapter without a dump`() {
        val environment = appEnvironment(context)
        assertTrue(
            "a no-dump report still prints an adapter line: $environment",
            Regex("(?m)^rom adapter: \\S+ \\(measured=\\w+").containsMatchIn(environment)
        )
        assertFalse(
            "without a module dump the app cannot claim the module's coloros id",
            environment.contains("rom adapter: coloros (measured=")
        )
    }

    @Test
    fun `an app-only samsung report keeps the local brand adapter`() {
        // Seven Samsung reports in the corpus carry no module dump/tree (module never loaded), e.g.
        // `.pm/evidence/u1129/duo-report-20261128-150938/manifest.json` (SM-A166P, product
        // a16xmnsins, SDK 37). They cannot be replayed through the marker vector, but the no-dump path
        // must still print the local brand adapter, not an invented family.
        val local = reportRom(
            "samsung", "samsung", "a16xmnsins", "samsung/a16xm/a16xmnsins:17",
            emptyList(), 37, RomMarkers.UNKNOWN
        )
        assertEquals("samsung", local.id)
        assertEquals("samsung", reportAdapterId(local, ""))
    }

    @Test
    fun `the zip manifest uses the module id`() {
        val file = writeReportZip(
            context,
            report = "diagnostics",
            logs = "logs",
            status = "status",
            dump = colorosDump
        )
        assertNotNull("zip must be written", file)
        ZipFile(file!!).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json"))
                .bufferedReader().readText()
            val adapter = JSONObject(manifest).getJSONObject("adapter")
            assertEquals("coloros", adapter.getString("id"))
            assertEquals(
                "the manifest marker must be the module's, not the local adapter's",
                "class:com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView",
                adapter.getString("marker")
            )
        }
    }
}
