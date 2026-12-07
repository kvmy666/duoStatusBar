package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.diagnostics.AttachTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R38-C: replay the u1207 field facts through the report-truth API.
 *
 * The 51 fixtures under `replay/report-u1207` are trimmed, de-identified copies of the 51 field
 * reports: only the stable tokens a report displays are kept. Nothing here changes eligibility; the
 * replay pins two display facts (the load line and the attach-stage selection) and one existing
 * eligibility mapping, then proves the eligibility code does not reference either new type.
 *
 * This file is written before the implementation on purpose: on the base branch it must fail to
 * compile because [ModuleLoadReport.of] has no `status` parameter, [ModuleLoadReport.format] has no
 * `loadProof` parameter, and [AttachTrace] does not exist yet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportTruthReplayTest {

    private val fixtures: List<ReplayFixture> by lazy {
        (1..51).map { n ->
            val id = "u1207-%02d".format(n)
            parse(id, load(id))
        }
    }

    @Test
    fun `loaded truth over all 51 field reports`() {
        assertEquals("the replay corpus is the 51 u1207 reports", 51, fixtures.size)
        val context: Context = ApplicationProvider.getApplicationContext()

        val loadedByFixture = LinkedHashMap<String, Pair<String, String>>()
        for (fixture in fixtures) {
            val health = ModuleHealth(
                state = ModuleState.valueOf(fixture.health),
                loadedAt = if (fixture.loadStamp == 1) 1_000L else 0L,
                appUpdatedAt = 0L,
                mode = ModuleMode.DUO
            )
            // A present status proves the module ran; the stage/attached tokens mirror what the
            // module wrote. u1207-10 never reported, so it has no status at all.
            val status = if (fixture.status == "present") {
                "process=com.android.systemui pid=1 · owner=duo · " +
                    "stage=${fixture.stage} · attached=${fixture.attached}"
            } else {
                ""
            }
            val line = ModuleLoadReport.of(
                context = context,
                health = health,
                capture = null,
                captureText = "",
                captureFailure = null,
                // Field path: the auto-report passes moduleLoadAt = 0 and the stored stamp is only
                // reachable as health.loadedAt (1_000L when load_stamp=1). This is the call shape
                // that produced the real `loaded=no` bug, so the replay must not mask it by
                // forwarding the stamp; the fix must read health.loadedAt itself.
                moduleLoadAt = 0L,
                heartbeatAt = when (fixture.heartbeat) {
                    "fresh" -> 9_000L
                    "stale" -> 1L // now=10_000L -> older than the 90s stale window
                    else -> 0L
                },
                now = 10_000L,
                status = status
            )
            loadedByFixture[fixture.id] = tokens(line, "loaded") to tokens(line, "reason")
        }

        val notLoaded = loadedByFixture.filterValues { it.first == "no" }
        assertEquals("exactly one field report is honestly not loaded", 1, notLoaded.size)
        assertEquals(setOf("u1207-10"), notLoaded.keys)
        assertEquals("framework_unsupported", notLoaded.getValue("u1207-10").second)
        for ((id, result) in loadedByFixture.filterKeys { it != "u1207-10" }) {
            assertEquals("$id must report loaded=yes", "yes", result.first)
            assertEquals("$id must report reason=none", "none", result.second)
        }

        // The old line lied: 50 reports said loaded=no, 48 of them with reason=none, yet the
        // module was demonstrably running (the status block above). This count documents the lie.
        assertEquals(50, fixtures.count { it.diagnosisLoaded == "no" })
        assertEquals(
            48,
            fixtures.count { it.diagnosisLoaded == "no" && it.diagnosisReason == "none" }
        )
    }

    @Test
    fun `attach stage selection over all 51 field reports`() {
        val attachedReports = fixtures.filter { it.attached == "true" }

        // (d) before: 22 attached reports still carry a raw settings retry no_answer line.
        val before = attachedReports.count { fixture ->
            fixture.attachLines.any { isSettingsRetry(it) }
        }
        assertEquals("22 attached reports contain a superseded settings retry", 22, before)

        var after = 0
        for (fixture in attachedReports) {
            val selected = AttachTrace.select(fixture.attachLines, attached = true)
            for (line in selected) {
                if (isSettingsRetry(line)) {
                    // (a) an attached report must not keep a settings retry failure.
                    assertFalse(
                        "${fixture.id} kept a settings retry: $line",
                        reasonOf(line) in setOf("no_answer", "provider_unreachable")
                    )
                }
            }
            if (selected.any { isSettingsRetry(it) }) after++
        }
        assertEquals("no attached report may keep a settings retry", 0, after)

        // (b) a detached report that stopped must keep exactly the last line per surface.
        val detachedWithStops = fixtures.filter { fixture ->
            fixture.attached == "false" &&
                fixture.attachLines.any { stateOf(it) == "stop" }
        }
        assertTrue("the corpus must exercise a detached stop", detachedWithStops.isNotEmpty())
        for (fixture in detachedWithStops) {
            val selected = AttachTrace.select(fixture.attachLines, attached = false)
            assertFalse("${fixture.id} must select at least one line", selected.isEmpty())
            val stopLines = fixture.attachLines.filter { stateOf(it) == "stop" }
            val bySurface = stopLines.groupBy { surfaceOf(stageOf(it)) }
            for ((surface, lines) in bySurface) {
                assertNotNull("${fixture.id} has a stop line without a surface", surface)
                val last = lines.last()
                assertTrue(
                    "${fixture.id} must keep the last $surface line: $last",
                    selected.contains(last)
                )
                for (earlier in lines.dropLast(1)) {
                    assertFalse(
                        "${fixture.id} must drop the superseded $surface line: $earlier",
                        selected.contains(earlier)
                    )
                }
            }
        }

        // (c) the Duo real-failure report: detached, with only a settings retry, must keep it.
        val realFailure = fixtures.single { it.id == "u1207-17" }
        assertEquals("false", realFailure.attached)
        val retry = realFailure.attachLines.single { isSettingsRetry(it) }
        assertTrue(
            "u1207-17 must keep its real settings retry",
            AttachTrace.select(realFailure.attachLines, attached = false).contains(retry)
        )
    }

    @Test
    fun `eligibility replay of the evidence thin deferrals`() {
        val thin = fixtures.filter {
            it.app == "2.2.0" && it.lastFailure.startsWith("evidence-thin:")
        }
        val byToken = thin.groupingBy { it.lastFailure }.eachCount()

        // Derived from the fixtures: 39 app-2.2.0 evidence-thin reports, not the 41 the brief
        // predicted. The brief expected stale=11 unknown=11 not-loaded=10 fresh-dump-blank=9, but
        // the evidence also holds two fresh-status-blank reports, and the four claimed counts do
        // not match the raw lastFailure= values. The fixtures win; nothing is invented here.
        assertEquals(39, thin.size)
        assertEquals(10, byToken["evidence-thin:stale"])
        assertEquals(11, byToken["evidence-thin:unknown"])
        assertEquals(9, byToken["evidence-thin:not-loaded"])
        assertEquals(7, byToken["evidence-thin:fresh-dump-blank"])
        assertEquals(2, byToken["evidence-thin:fresh-status-blank"])

        for (fixture in thin) {
            val token = fixture.lastFailure.removePrefix("evidence-thin:")
            val (freshness, cause) = when (token) {
                "stale" -> BaselineFreshness.STALE to ""
                "unknown" -> BaselineFreshness.UNKNOWN to ""
                "not-loaded" -> BaselineFreshness.NOT_LOADED to ""
                "fresh-dump-blank" -> BaselineFreshness.FRESH to "dump-blank"
                "fresh-status-blank" -> BaselineFreshness.FRESH to "status-blank"
                else -> throw AssertionError("unmapped evidence-thin token on ${fixture.id}: $token")
            }
            assertEquals(
                "${fixture.id} must reproduce ${fixture.lastFailure}",
                fixture.lastFailure,
                AutoReportEligibility.deferDetail(freshness, false, null, cause)
            )
        }

        // Items 1-2 are display-only: eligibility must not read either new type.
        val eligibility = sourceOf("settings/AutoReportEligibility.kt")
        val manager = sourceOf("settings/AutoReportManager.kt")
        for (source in listOf(eligibility, manager)) {
            assertFalse("eligibility/manager must not reference ModuleLoadReport", source.contains("ModuleLoadReport"))
            assertFalse("eligibility/manager must not reference AttachTrace", source.contains("AttachTrace"))
        }

        // Current-state observation. The brief predicted 10 not-loaded fixtures with 9 reporting
        // health=OK and attached=true. The fixtures hold 10 not-loaded tokens across all versions,
        // but only 6 are OK+attached; u1207-27/29/48 are IOS_ACTIVE and detached. Exactly one
        // (u1207-10) is the genuinely never-loaded, status-absent report. The truthful numbers are
        // asserted; the rest is reported, not invented.
        val notLoaded = fixtures.filter { it.lastFailure == "evidence-thin:not-loaded" }
        assertEquals(10, notLoaded.size)
        assertEquals(
            listOf("u1207-10"),
            notLoaded.filter { it.health == "NEVER_LOADED" }.map { it.id }
        )
        assertEquals(
            listOf("u1207-10"),
            notLoaded.filter { it.status == "absent" }.map { it.id }
        )
        assertEquals(9, notLoaded.count { it.status == "present" })
        assertEquals(6, notLoaded.count { it.health == "OK" && it.attached == "true" })
    }

    @Test
    fun `format keeps the old line when load proof is absent`() {
        // The new format parameter is the pure half of the report-truth fix. `loadProof = false`
        // must keep the legacy token shape exactly.
        val line = ModuleLoadReport.format(
            loadedAt = 0L,
            heartbeatAt = 0L,
            now = 10_000L,
            sdk = 35,
            lsposedInstalled = false,
            scope = null,
            framework = "unknown",
            safeMode = false,
            cause = LoadCause.SCOPED_BUT_NOT_LOADED,
            loadProof = false
        )
        assertTrue(line, line.startsWith("module load diagnosis: loaded=no "))
        assertTrue(line, line.endsWith("reason=stale_stamp"))
    }

    // ---------------------------------------------------------------------------------------------

    private data class ReplayFixture(
        val id: String,
        val app: String,
        val health: String,
        val loadStamp: Int,
        val heartbeat: String,
        val status: String,
        val diagnosisLoaded: String,
        val diagnosisReason: String,
        val attached: String,
        val stage: String,
        val dump: String,
        val dumpBuild: Int,
        val attachLines: List<String>,
        val lastFailure: String
    )

    private fun load(id: String): String {
        val stream = javaClass.classLoader
            ?.getResourceAsStream("replay/report-u1207/$id.txt")
        assertNotNull("missing fixture: replay/report-u1207/$id.txt", stream)
        return stream!!.bufferedReader().use { it.readText() }
    }

    private fun parse(id: String, text: String): ReplayFixture {
        val facts = LinkedHashMap<String, String>()
        val attachLines = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("attach=")) {
                // The fixture stores the stable form; restore the raw dump line for AttachTrace.
                attachLines.add("attach: " + line.removePrefix("attach="))
                continue
            }
            val key = line.substringBefore("=")
            facts[key] = line.substringAfter("=", "")
        }
        fun value(key: String): String =
            facts[key] ?: throw AssertionError("$id is missing fixture key '$key'")
        val diagnosis = value("diagnosis_before")
        return ReplayFixture(
            id = id,
            app = value("app"),
            health = value("health"),
            loadStamp = value("load_stamp").toInt(),
            heartbeat = value("heartbeat"),
            status = value("status"),
            diagnosisLoaded = Regex("""loaded=(\S+)""").find(diagnosis)?.groupValues?.get(1)
                ?: throw AssertionError("$id has no diagnosis loaded token"),
            diagnosisReason = Regex("""reason=(\S+)""").find(diagnosis)?.groupValues?.get(1)
                ?: throw AssertionError("$id has no diagnosis reason token"),
            attached = value("attached"),
            stage = value("stage"),
            dump = value("dump"),
            dumpBuild = value("dump_build").toInt(),
            attachLines = attachLines,
            lastFailure = value("last_failure")
        )
    }

    private fun tokens(line: String, key: String): String =
        Regex("(?:^|\\s)" + Regex.escape(key) + "=(\\S+)")
            .find(line)?.groupValues?.get(1)
            ?: throw AssertionError("missing $key= token in: $line")

    private fun isSettingsRetry(line: String): Boolean =
        stageOf(line) == "settings" && stateOf(line) == "retry"

    private fun stageOf(line: String): String? =
        Regex("\\bstage=(\\S+)").find(line)?.groupValues?.get(1)

    private fun stateOf(line: String): String? =
        Regex("\\bstate=(\\S+)").find(line)?.groupValues?.get(1)

    private fun reasonOf(line: String): String? =
        Regex("\\breason=(\\S+)").find(line)?.groupValues?.get(1)

    /** The last underscore token of a stage name: home/keyguard/shade/qs, else null (settings). */
    private fun surfaceOf(stage: String?): String? {
        if (stage == null) return null
        val surface = stage.substringAfterLast('_')
        return surface.takeIf { it in setOf("home", "keyguard", "shade", "qs") }
    }

    /** Same File-relative helper style as AutoReportCollectorTest. */
    private fun sourceOf(relative: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/$relative"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel"))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("$relative not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
