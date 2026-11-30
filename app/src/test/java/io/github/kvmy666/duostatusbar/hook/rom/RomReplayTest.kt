package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R25 L3-2: the measured-corpus replay for the M2 marker-first cutover.
 *
 * Every row is generated from the read-only evidence corpus (`.pm/evidence/u1127`, `u1129`, `u1130`):
 * the identity, the `FamilyMarker.CLASS_PROBES` present in the status-bar view tree (plus the module's
 * own `rom family:` marker), and the probe ids the container probes resolved or the tree carries. The
 * test feeds that vector through the same `FamilyMarker.select` + `RomDetection.forThisRom` path the
 * runtime uses and asserts the family and `measured` flag did not change for OxygenOS, HyperOS and
 * Samsung, and did change exactly where the brief expects it.
 *
 * The corpus has 50 app-side Samsung reports; 43 carry a module dump/view tree and are replayed. The
 * other 7 are app-only (no module dump, no tree), so they carry no marker vector to replay; they are
 * listed in the TSV comments rather than invented.
 */
class RomReplayTest {

    private data class Row(
        val reportId: String,
        val manufacturer: String,
        val brand: String,
        val product: String,
        val display: String,
        val sdk: Int,
        val classes: Set<String>,
        val ids: Set<String>,
        val expectedAdapter: String,
        val expectedMeasured: Boolean
    )

    private fun rows(file: String): List<Row> {
        val stream = javaClass.classLoader?.getResourceAsStream("replay/rom/$file")
        assertNotNull("missing fixture: replay/rom/$file", stream)
        return stream!!.bufferedReader().useLines { lines ->
            lines
                .filterNot { it.startsWith("#") }
                .filter { it.isNotBlank() }
                .map { line ->
                    val c = line.split('\t')
                    assertEquals("$file row must have 10 columns: $line", 10, c.size)
                    Row(
                        reportId = c[0],
                        manufacturer = c[1],
                        brand = c[2],
                        product = c[3],
                        display = c[4],
                        sdk = c[5].toInt(),
                        classes = c[6].split(';').filter { it.isNotBlank() }.toSet(),
                        ids = c[7].split(';').filter { it.isNotBlank() }.toSet(),
                        expectedAdapter = c[8],
                        expectedMeasured = c[9].toBooleanStrict()
                    )
                }
                .toList()
        }
    }

    private fun allRows(): List<Row> = listOf("u1127.tsv", "u1129.tsv", "u1130.tsv").flatMap(::rows)

    @Test
    fun `every measured row keeps its family and measured flag`() {
        val failures = mutableListOf<String>()
        for (row in allRows()) {
            val facts = DeviceFacts(brand = row.brand, product = row.product, sdk = row.sdk)
            val selection = FamilyMarker.select(
                MarkerVector(classes = row.classes, ids = row.ids),
                facts
            )
            // The selection itself is the family proof. The package-read markers are represented only
            // when the row's measured classes prove MIUI: the HyperOS rows carry a `Miui*` class (the
            // dump's proof), so this is not manufactured from the selected family alone. Any other row
            // replays with UNKNOWN and still has to reach its expected family.
            val markers = if (row.classes.any { it.startsWith("Miui") }) {
                RomMarkers.of(systemUiApplicationClass = "com.android.systemui.MiuiSystemUIApplication")
            } else {
                RomMarkers.UNKNOWN
            }
            val rom = RomDetection.forThisRom(
                row.manufacturer, row.brand, row.product, row.display,
                api = row.sdk, markers = markers, selection = selection
            )
            if (rom.id != row.expectedAdapter || rom.measured != row.expectedMeasured) {
                failures += "${row.reportId}: selection=${selection.family} " +
                    "adapter=${rom.id} measured=${rom.measured} " +
                    "expected=${row.expectedAdapter}/${row.expectedMeasured}"
            }
        }
        assertTrue("replay mismatches:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun `the replay covers the measured corpus counts`() {
        val rows = allRows()
        val byAdapter = rows.groupingBy { it.expectedAdapter }.eachCount()

        assertEquals("u1127 + u1129 + u1130 replay rows", 66, rows.size)
        assertEquals("OxygenOS reports", 9, byAdapter["oxygenos"] ?: 0)
        assertEquals("HyperOS reports", 5, byAdapter["hyperos"] ?: 0)
        assertEquals("module-dump Samsung reports", 43, byAdapter["samsung"] ?: 0)
        // The changed/edge rows: RMX3301, RMX5011 -> coloros; NX809J, moto g62, moto g04s -> aosp;
        // R35, LGE -> lineage; V2463A -> vivo; A065 -> nothing.
        assertEquals("changed ColorOS rows", 2, byAdapter["coloros"] ?: 0)
        assertEquals("changed AOSP rows", 3, byAdapter["aosp"] ?: 0)
        assertEquals("changed Lineage rows", 2, byAdapter["lineage"] ?: 0)
        assertEquals("changed vivo rows", 1, byAdapter["vivo"] ?: 0)
        assertEquals("changed Nothing rows", 1, byAdapter["nothing"] ?: 0)
    }

    @Test
    fun `the replay files name their evidence source`() {
        for (file in listOf("u1127.tsv", "u1129.tsv", "u1130.tsv")) {
            val stream = javaClass.classLoader?.getResourceAsStream("replay/rom/$file")
            assertNotNull("missing fixture: replay/rom/$file", stream)
            val first = stream!!.bufferedReader().use { it.readLine() }
            assertTrue(
                "$file must start with a source comment: $first",
                first.startsWith("# source: .pm/evidence/")
            )
        }
    }
}
