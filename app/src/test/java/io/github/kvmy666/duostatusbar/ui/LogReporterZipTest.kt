package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import android.content.ContextWrapper
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.settings.AutoReportCollected
import io.github.kvmy666.duostatusbar.settings.AutoReportManager
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LogReporterZipTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A context whose external files dir is unavailable and whose files dir is [files]. */
    private class NoExternalContext(base: Context, private val files: File) : ContextWrapper(base) {
        override fun getExternalFilesDir(type: String?): File? = null
        override fun getFilesDir(): File = files
    }

    /**
     * The ZIP name is stamped to the second and [writeReportZip] refuses to overwrite, so tests that
     * land in the same second would collide. Clear this class's own reports first.
     */
    @Before
    fun clearOldReports() {
        val dir = RuntimeEnvironment.getApplication().getExternalFilesDir("diagnostics")
        dir?.listFiles { f -> f.isFile && f.name.startsWith("duo-report-") }?.forEach { it.delete() }
    }

    @Test
    fun writeReportZipCreatesZipWithExpectedEntries() {
        val context = RuntimeEnvironment.getApplication()
        val file = writeReportZip(
            context,
            report = "diag-body",
            logs = "logcat-body",
            status = "status-body",
            dump = "dump-body"
        )
        assertNotNull(file)
        assertTrue(file!!.exists())
        ZipFile(file).use { zf ->
            assertNotNull(zf.getEntry("manifest.json"))
            assertNotNull(zf.getEntry("diagnostics.txt"))
            assertNotNull(zf.getEntry("module-log.txt"))
            assertNotNull(zf.getEntry("logcat.txt"))
        }
    }

    @Test
    fun `zip manifest carries the same install id as DuoPrefs`() {
        val context = RuntimeEnvironment.getApplication()
        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = "status",
            dump = "dump"
        )
        assertNotNull(file)
        val expected = DuoPrefs.installId(context)
        ZipFile(file!!).use { zf ->
            val m = JSONObject(
                zf.getInputStream(zf.getEntry("manifest.json")).bufferedReader().readText()
            )
            assertEquals(expected, m.getString("installId"))
        }
    }

    @Test
    fun `stale diagnostic dump is labelled in the zip`() {
        val context = RuntimeEnvironment.getApplication()
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: 1.4.2 (code 23, debug=false)\n" +
            "build:\n  x=1"
        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = "status",
            dump = dump
        )
        assertNotNull(file)
        ZipFile(file).use { zf ->
            val text = zf.getInputStream(zf.getEntry("diagnostics-dump.txt"))
                .bufferedReader().readText()
            assertTrue(text.startsWith("[stale diagnostic dump from 1.4.2"))
            assertTrue("the original evidence must survive", text.contains("version: 1.4.2"))
        }
    }

    @Test
    fun `evidenceLive false drops the stored status history and dump`() {
        val context = RuntimeEnvironment.getApplication()
        val status = "process=com.android.systemui pid=7525 · owner=ios · stage=2"
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: ${BuildConfig.VERSION_NAME} (code 1, debug=false)\n" +
            "DUMP-MARKER\n"
        val report = buildDiagnostics(
            context = context,
            settings = DuoSettings(),
            status = status,
            history = listOf("HISTORY-MARKER"),
            dump = dump,
            moduleLoadAt = 0L,
            dumpAt = 123L,
            evidenceLive = false
        )
        assertFalse("stored status must be gone: $report", report.contains("owner=ios"))
        assertFalse(
            "stored status must be gone: $report",
            report.contains("process=com.android.systemui")
        )
        assertFalse("stored history must be gone: $report", report.contains("HISTORY-MARKER"))
        assertFalse("stored dump must be gone: $report", report.contains("DUMP-MARKER"))
        assertTrue(
            "the report must say there is no live module report: $report",
            report.contains("no report yet")
        )
    }

    @Test
    fun `an evidence dead zip carries no stored status or dump`() {
        val context = RuntimeEnvironment.getApplication()
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: ${BuildConfig.VERSION_NAME} (code 1, debug=false)\n" +
            "DUMP-MARKER\n"
        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = "STATUS-MARKER",
            dump = dump,
            evidenceLive = false
        )
        assertNotNull(file)
        ZipFile(file!!).use { zf ->
            assertNull("a dead dump must not be embedded", zf.getEntry("diagnostics-dump.txt"))
            val moduleLog = zf.getInputStream(zf.getEntry("module-log.txt"))
                .bufferedReader().readText()
            assertFalse("stored dump must be gone: $moduleLog", moduleLog.contains("DUMP-MARKER"))
            assertFalse("stored status must be gone: $moduleLog", moduleLog.contains("STATUS-MARKER"))
        }
    }

    @Test
    fun `the shared evidence gate keeps same-build status and dump out of the zip`() {
        val context = RuntimeEnvironment.getApplication()
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: ${BuildConfig.VERSION_NAME} (code 1, debug=false)\n" +
            "DUMP-MARKER\n"
        val evidence = reportEvidence(
            status = "STATUS-MARKER",
            dump = dump,
            dumpAt = 123L,
            evidenceLive = false
        )
        assertEquals("", evidence.status)
        assertEquals("", evidence.dump)
        assertEquals(0L, evidence.dumpAt)

        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = evidence.status,
            dump = evidence.dump,
            dumpAt = evidence.dumpAt,
            evidenceLive = false
        )
        assertNotNull(file)
        ZipFile(file!!).use { zf ->
            assertNull("a dead dump must not be embedded", zf.getEntry("diagnostics-dump.txt"))
            val moduleLog = zf.getInputStream(zf.getEntry("module-log.txt"))
                .bufferedReader().readText()
            assertFalse("stored dump must be gone: $moduleLog", moduleLog.contains("DUMP-MARKER"))
            assertFalse("stored status must be gone: $moduleLog", moduleLog.contains("STATUS-MARKER"))
        }
    }

    @Test
    fun `a blank dump ignores a stored dump time and adds no dump entry`() {
        val context = RuntimeEnvironment.getApplication()
        DuoPrefs.writeDump(context, "")
        assertTrue("setup must leave a stored stamp", DuoPrefs.dumpAt(context) > 0L)
        val evidence = reportEvidence("STATUS-MARKER", "", 0L, evidenceLive = true)

        assertEquals("a blank dump has no dump time", 0L, evidenceDumpTime(context, evidence, true))

        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = evidence.status,
            dump = evidence.dump,
            dumpAt = evidence.dumpAt
        )
        assertNotNull(file)
        ZipFile(file!!).use { zf ->
            assertNull("a blank dump must not add a dump entry", zf.getEntry("diagnostics-dump.txt"))
        }
    }

    @Test
    fun `current diagnostic dump is unchanged in the zip`() {
        val context = RuntimeEnvironment.getApplication()
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: ${BuildConfig.VERSION_NAME} (code 1, debug=false)\n" +
            "build:\n  x=1"
        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = "status",
            dump = dump
        )
        assertNotNull(file)
        ZipFile(file).use { zf ->
            val text = zf.getInputStream(zf.getEntry("diagnostics-dump.txt"))
                .bufferedReader().readText()
            assertFalse(text.startsWith("[stale"))
            assertEquals(dump, text)
        }
    }

    @Test
    fun `a null external dir falls back to filesDir diagnostics`() {
        val base = RuntimeEnvironment.getApplication()
        val files = tmp.newFolder("files")
        val file = writeReportZip(
            NoExternalContext(base, files),
            report = "diag",
            logs = "logs",
            status = "status",
            dump = "dump"
        )
        assertNotNull("the fallback directory must produce a zip", file)
        assertEquals(File(files, "diagnostics"), file!!.parentFile)
        assertTrue(file.exists())
        assertTrue("the zip must carry bytes", file.length() > 0L)
    }

    @Test
    fun `two reports in the same second get distinct files`() {
        val context = RuntimeEnvironment.getApplication()
        val first = writeReportZip(context, "diag-1", "logs", "status", "dump")
        val second = writeReportZip(context, "diag-2", "logs", "status", "dump")
        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(
            "a same-second report must not collide with the overwrite refusal",
            first!!.absolutePath,
            second!!.absolutePath
        )
        assertTrue(first.exists())
        assertTrue(second.exists())
    }

    @Test
    fun `a prune failure keeps the written zip`() {
        val context = RuntimeEnvironment.getApplication()
        val failures = mutableListOf<String>()
        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = "status",
            dump = "dump",
            prune = { _, _, _ -> throw SecurityException("denied") },
            onFailure = { failures += it }
        )
        assertNotNull("a prune failure must not discard a written zip", file)
        assertTrue(file!!.exists())
        assertEquals(listOf("prune"), failures)
    }

    @Test
    fun `a write failure names the stage and deletes the partial file`() {
        val context = RuntimeEnvironment.getApplication()
        var attempted: File? = null
        val failures = mutableListOf<String>()
        val file = writeReportZip(
            context,
            report = "diag",
            logs = "logs",
            status = "status",
            dump = "dump",
            writer = { destination, _ ->
                attempted = destination
                destination.writeText("partial")
                throw IOException("disk full")
            },
            onFailure = { failures += it }
        )
        assertNull(file)
        assertEquals(listOf("write:IOException"), failures)
        assertNotNull(attempted)
        assertFalse("the partial file must be deleted", attempted!!.exists())
    }

    @Test
    fun `a built report prints the trigger and dedup after the header and before settings`() {
        val report = buildDiagnostics(
            context = RuntimeEnvironment.getApplication(),
            settings = DuoSettings(),
            status = "",
            history = emptyList(),
            dump = "",
            moduleLoadAt = 0L,
            trigger = "first:app-open",
            dedupKey = "0123456789abcdef"
        )
        val header = report.indexOf("report completeness:")
        val trigger = report.indexOf("report trigger: first:app-open")
        val dedup = report.indexOf("dedup=0123456789abcdef")
        val settings = report.indexOf("settings:")
        assertTrue("the trigger line must be present: $report", trigger > header)
        assertTrue("the dedup line must be present: $report", dedup > trigger)
        assertTrue("both lines must precede settings: $report", dedup < settings)
    }

    @Test
    fun `a blank trigger is omitted and dedup reads none`() {
        val report = buildDiagnostics(
            context = RuntimeEnvironment.getApplication(),
            settings = DuoSettings(),
            status = "",
            history = emptyList(),
            dump = "",
            moduleLoadAt = 0L
        )
        assertFalse("a blank trigger must not print a trigger line", report.contains("report trigger:"))
        assertTrue("dedup must always print: $report", report.contains("dedup=none"))
        assertFalse("no wait means no settle line: $report", report.contains("report settle:"))
    }

    // R41-B3: the settle result follows dedup= and never appears when the report did not wait.
    @Test
    fun `the settle result follows dedup and precedes settings`() {
        val report = buildDiagnostics(
            context = RuntimeEnvironment.getApplication(),
            settings = DuoSettings(),
            status = "",
            history = emptyList(),
            dump = "",
            moduleLoadAt = 0L,
            dedupKey = "0123456789abcdef",
            settle = "timeout surfaces=home,shade"
        )
        val dedup = report.indexOf("dedup=0123456789abcdef")
        val settle = report.indexOf("report settle: timeout surfaces=home,shade")
        val settings = report.indexOf("settings:")
        assertTrue("the settle line must be present: $report", settle > dedup)
        assertTrue("the settle line must precede settings: $report", settle < settings)
    }

    // R41-B3: a current dump's module panel facts are authoritative; an old dump falls back to the
    // app adapter and says so.
    private fun panelManifest(dump: String): JSONObject {
        val context = RuntimeEnvironment.getApplication()
        val file = writeReportZip(context, "diag", "logs", "status", dump)
        assertNotNull(file)
        return ZipFile(file!!).use { zf ->
            JSONObject(zf.getInputStream(zf.getEntry("manifest.json")).bufferedReader().readText())
                .getJSONObject("adapter")
        }
    }

    @Test
    fun `a current dump module panel facts win and do not contradict`() {
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: ${BuildConfig.VERSION_NAME} (code 1, debug=false)\n" +
            "rom adapter:\n  id=aosp label=AOSP measured=false\n" +
            "  shadeMeasured=true coverHook=false panelExpansionKind=panel_type_5arg " +
            "panelHookMeasured=true panelOwnerAvailable=false\n"

        val adapter = panelManifest(dump)

        assertEquals("module", adapter.getString("panelFactsSource"))
        assertEquals("true", adapter.getString("shadeMeasured"))
        assertEquals("false", adapter.getString("coverHook"))
        assertEquals("panel_type_5arg", adapter.getString("panelExpansionKind"))
        assertEquals("true", adapter.getString("panelHookMeasured"))
        assertEquals("false", adapter.getString("panelOwnerAvailable"))
    }

    @Test
    fun `an old dump panel line falls back to the app adapter`() {
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: 1.4.2 (code 23, debug=false)\n" +
            "rom adapter:\n  id=aosp label=AOSP measured=false\n" +
            "  shadeMeasured=true coverHook=false panelExpansionKind=panel_type_5arg " +
            "panelHookMeasured=true panelOwnerAvailable=false\n"

        val adapter = panelManifest(dump)

        assertEquals("app", adapter.getString("panelFactsSource"))
    }

    @Test
    fun `the module measured token wins and an old dump falls back`() {
        val measured = "rom adapter:\n  id=coloros label=ColorOS measured=true\n"
        assertEquals(true, moduleAdapterMeasured(measured))
        assertNull(
            "a dump without the token must not claim a measurement",
            moduleAdapterMeasured("rom adapter:\n  id=coloros label=ColorOS\n")
        )
        assertNull(
            "the inline app line is not the module block",
            moduleAdapterMeasured("rom adapter: aosp (measured=false)")
        )
        val environment = appEnvironment(RuntimeEnvironment.getApplication(), measured)
        assertTrue("the module measured flag must win: $environment", environment.contains("measured=true"))
    }

    @Test
    fun `an absent lsposed manager reads package none and installed false`() {
        assertEquals(
            "lsposed manager: package=none installed=false",
            lsposedManagerLine(installed = false)
        )
    }

    @Test
    fun `the official manager selects the lsposed fork`() {
        assertEquals(
            "lsposed manager: package=org.lsposed.manager fork=lsposed label=LSPosed " +
                "version=1.9.2 (code 7024)",
            lsposedManagerLine(
                installed = true,
                packageName = "org.lsposed.manager",
                fork = "lsposed",
                label = "LSPosed",
                versionName = "1.9.2",
                versionCode = 7024
            )
        )
    }

    @Test
    fun `the vector manager selects the vector fork`() {
        assertEquals(
            "lsposed manager: package=org.matrix.vector.manager fork=vector label=Vector " +
                "version=2.0 (code 7024)",
            lsposedManagerLine(
                installed = true,
                packageName = "org.matrix.vector.manager",
                fork = "vector",
                label = "Vector",
                versionName = "2.0",
                versionCode = 7024
            )
        )
    }

    @Test
    fun `a vector only package manager is detected`() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).addPackage("org.matrix.vector.manager")

        assertEquals("vector", installedLsposedManager(context)?.fork)
        val environment = appEnvironment(context)
        assertTrue(
            "the environment must name the vector fork: $environment",
            environment.contains(
                "lsposed manager: package=org.matrix.vector.manager fork=vector"
            )
        )
    }

    @Test
    fun `lsposed manager label and version are bounded and single line`() {
        val line = lsposedManagerLine(
            installed = true,
            label = "A\nB\tC".repeat(80),
            versionName = "1." + "2".repeat(80),
            versionCode = 7024
        )
        assertTrue(
            line.startsWith("lsposed manager: package=org.lsposed.manager fork=lsposed label=")
        )
        assertFalse("the line must carry no newline or control char: $line", line.contains("\n"))
        assertFalse("the line must carry no tab: $line", line.contains("\t"))
        assertFalse("the line must carry no control char: $line", line.any { it < ' ' })
        val label = line.substringAfter("label=").substringBefore(" version=")
        val version = line.substringAfter("version=").substringBefore(" (code")
        assertTrue("the label must be at most 64 chars: ${label.length}", label.length <= 64)
        assertTrue("the version must be at most 32 chars: ${version.length}", version.length <= 32)
        assertTrue(line.endsWith(" (code 7024)"))
        assertTrue("the whole line must stay bounded: ${line.length}", line.length <= 200)
    }

    @Test
    fun `auto report manager names the zip stage`() {
        val base = RuntimeEnvironment.getApplication()
        // A file where the directory should be: the fallback dir cannot be created, so the stage is `dir`.
        val notADir = tmp.newFile("files-not-a-dir")
        val collected = AutoReportCollected(
            report = "diag",
            logs = "logs",
            status = "status",
            dump = "dump",
            sections = 0,
            problems = emptyList()
        )
        try {
            AutoReportManager.zip(NoExternalContext(base, notADir), collected)
            org.junit.Assert.fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(
                "the failure must name the stage: ${e.message}",
                e.message.orEmpty().contains("zip unavailable: dir")
            )
        }
    }
}
