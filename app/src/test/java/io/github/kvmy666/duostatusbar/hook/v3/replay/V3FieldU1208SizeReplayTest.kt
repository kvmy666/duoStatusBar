package io.github.kvmy666.duostatusbar.hook.v3.replay

import io.github.kvmy666.duostatusbar.hook.v3.IosV3Size
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SizeChain
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SizeShare
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SizeSource
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * R39-KG item 1: replay the u1208 iOS field size sequence and prove the keyguard no longer resolves
 * `NONE` when only the home bar measured a clock.
 *
 * The fixtures are the sanitized `v3 size:` events of the five u1208 reports
 * (`app/src/test/resources/replay/field-u1208`). Each body line is
 * `surface|source|inkPx|boxPx` in the log's chronological order, and the headers carry only the
 * fixture source token, family, sdk and a short note — never a report directory or install id.
 *
 * [IosV3SizeShare] is the production helper under test; nothing here re-implements its rule. The
 * simulation mirrors the engine's `resolvedSize` order: a non-HOME surface reuses a published stock
 * owner first, an own STOCK_INK is published as the stock owner, an own CLOCK is published as the
 * clock owner (home always wins, else the first clock), and an own NONE reuses a published stock
 * owner before the published clock.
 * Every event is processed, then a final attach/applyLayout pass resolves each surface from its last
 * observed source.
 *
 * The five field reports are genuine regressions: on all of them the keyguard emitted `size_none`, so a
 * legacy stock-ink-only resolver leaves the keyguard at [IosV3SizeSource.NONE]. After the fix the
 * keyguard resolves `CLOCK` at the home ink (home-first rule), reused by `keyguard`.
 *
 * The test writes `build/reports/r39kg/field-u1208-size.tsv` and prints the same table. Violations are
 * accumulated so the whole matrix is written before the assertion fails.
 */
class V3FieldU1208SizeReplayTest {

    private val violations = mutableListOf<String>()

    @Test
    fun `u1208 field replay reuses the home clock for the keyguard`() {
        val fixtures = loadFixtures()
        if (fixtures.size != FIXTURE_COUNT) {
            violations += "fixtures=${fixtures.size} expected $FIXTURE_COUNT"
        }

        val cells = mutableListOf<Cell>()

        for (fixture in fixtures) {
            // (a) POSITIVE CONTROL: the stock-ink-only resolver cannot cross the clock gap, so the
            // keyguard stays NONE and the fixture is a genuine regression case.
            val legacy = replay(fixture, shareClock = false)
            val legacyKeyguard = legacy[IosV3Surface.KEYGUARD]
            if (legacyKeyguard == null || legacyKeyguard.source != IosV3SizeSource.NONE) {
                violations += "${fixture.name} positive-control: stock-ink-only keyguard=" +
                    "${legacyKeyguard?.source} expected NONE"
            }

            val resolved = replay(fixture, shareClock = true)
            val keyguard = resolved[IosV3Surface.KEYGUARD]

            if (keyguard == null) {
                violations += "${fixture.name} keyguard: no event to resolve"
                continue
            }

            val homeClock = fixture.lastEvent(IosV3Surface.HOME)
                ?.takeIf { it.source == IosV3SizeSource.CLOCK }
            val firstClock = fixture.events.firstOrNull { it.source == IosV3SizeSource.CLOCK }
            val expectedInk = homeClock?.inkPx ?: firstClock?.inkPx
            val homeHasClock = homeClock != null

            // (b) the keyguard resolves a positive CLOCK size, owned by the home bar when home measured
            // a clock.
            if (keyguard.source != IosV3SizeSource.CLOCK) {
                violations += "${fixture.name} keyguard: source=${keyguard.source} expected CLOCK"
            }
            if ((keyguard.inkPx ?: 0) <= 0) {
                violations += "${fixture.name} keyguard: inkPx=${keyguard.inkPx} expected > 0"
            }
            if (keyguard.reusedBy != KEYGUARD) {
                violations += "${fixture.name} keyguard: reusedBy=${keyguard.reusedBy} expected $KEYGUARD"
            }
            if (homeHasClock && keyguard.ownerSurface != HOME) {
                violations += "${fixture.name} keyguard: owner=${keyguard.ownerSurface} expected $HOME"
            }

            // (c) home-first rule: the keyguard ink equals the home clock ink when home has one, else
            // the first clock's ink.
            if (expectedInk != null && keyguard.inkPx != expectedInk) {
                violations += "${fixture.name} keyguard: inkPx=${keyguard.inkPx} " +
                    "expected $expectedInk (${if (homeHasClock) "home" else "first"} clock)"
            }

            // (d) no listed surface may end NONE.
            for (surface in SURFACES) {
                val size = resolved[surface] ?: continue
                if (size.source == IosV3SizeSource.NONE) {
                    violations += "${fixture.name} ${surface.name.lowercase()}: size_none"
                }
            }

            // (e) the owner-facing line names the CLOCK source and the keyguard reuse.
            val line = IosV3SizeChain.line(keyguard, KEYGUARD)
            if (!line.contains("source=CLOCK") || !line.contains("reusedBy=$KEYGUARD")) {
                violations += "${fixture.name} keyguard line: $line"
            }

            for (surface in SURFACES) {
                val size = resolved[surface] ?: continue
                cells += Cell(
                    fixture = fixture.name,
                    surface = surface.name.lowercase(),
                    source = size.source.name,
                    inkPx = size.inkPx ?: 0,
                    owner = size.ownerSurface,
                    reusedBy = size.reusedBy,
                    result = cellResult(surface, size, homeHasClock)
                )
            }
        }

        val report = writeMatrix(cells)
        printTable(cells)

        println(
            "R39-KG u1208 field replay: fixtures=${fixtures.size} cells=${cells.size} " +
                "violations=${violations.size} tsv=${report.absolutePath}"
        )

        if (violations.isNotEmpty()) {
            val shown = violations.joinToString("\n  - ", prefix = "\n  - ")
            fail("${violations.size} u1208 field replay violation(s):$shown")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Engine simulation (mirrors IosV3Engine.resolvedSize, uses the production IosV3SizeShare)
    // ---------------------------------------------------------------------------------------------

    /**
     * Replays the fixture in order and returns each surface's size after the final attach pass.
     *
     * @param shareClock false models the pre-fix resolver: only STOCK_INK is shared, so an own CLOCK
     *        is never published and a NONE surface is never resolved from a clock.
     */
    private fun replay(fixture: Fixture, shareClock: Boolean): Map<IosV3Surface, IosV3Size> {
        val sim = Simulator(shareClock)
        val lastEvent = LinkedHashMap<IosV3Surface, Event>()
        for (event in fixture.events) {
            val surface = surfaceOf(event.surface)
            lastEvent[surface] = event
            sim.resolve(surface, event.surface, sizeOf(event))
        }
        val resolved = LinkedHashMap<IosV3Surface, IosV3Size>()
        for (surface in SURFACES) {
            val event = lastEvent[surface] ?: continue
            resolved[surface] = sim.resolve(surface, event.surface, sizeOf(event))
        }
        return resolved
    }

    private class Simulator(private val shareClock: Boolean) {
        private var stockOwner: IosV3Size? = null
        private var clockOwner: IosV3Size? = null

        fun resolve(surface: IosV3Surface, surfaceKey: String, size: IosV3Size): IosV3Size {
            if (surface != IosV3Surface.HOME) {
                val owner = stockOwner
                if (owner != null && owner.source != IosV3SizeSource.NONE) {
                    return owner.copy(
                        ownerSurface = owner.ownerSurface.takeIf { it != "-" } ?: "first",
                        reusedBy = surfaceKey
                    )
                }
            }
            val own = IosV3SizeShare.own(size, surface, surfaceKey)
            when (own.source) {
                IosV3SizeSource.STOCK_INK -> stockOwner = own
                IosV3SizeSource.CLOCK -> if (shareClock) {
                    clockOwner = IosV3SizeShare.publishClock(clockOwner, own, surface)
                }
                IosV3SizeSource.NONE -> if (shareClock) {
                    // Mirror the fixed engine: a published STOCK_INK owner outranks a clock in the NONE
                    // branch, so HOME never adopts a clock while another surface measured the ink.
                    val stockReuse = stockOwner
                    if (stockReuse != null && stockReuse.source == IosV3SizeSource.STOCK_INK) {
                        return stockReuse.copy(
                            ownerSurface = stockReuse.ownerSurface.takeIf { it != "-" } ?: "first",
                            reusedBy = surfaceKey
                        )
                    }
                    IosV3SizeShare.reuseClock(clockOwner, surfaceKey)?.let { return it }
                }
                else -> Unit
            }
            return own
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun loadFixtures(): List<Fixture> {
        val url = V3FieldU1208SizeReplayTest::class.java.classLoader
            ?.getResource("replay/field-u1208")
            ?: error("missing classpath fixture directory replay/field-u1208")
        check(url.protocol == "file") { "replay/field-u1208 is not a filesystem directory: $url" }
        val dir = File(url.toURI())

        val index = File(dir, "index.tsv")
        check(index.isFile) { "missing index.tsv in replay/field-u1208" }
        val lines = index.readLines()
        val header = lines.firstOrNull { it.startsWith("# columns:") }
            ?.substringAfter("columns:", "")
            ?.trim()
            ?.split('\t')
            ?: error("index.tsv has no '# columns:' header")
        check(header == INDEX_COLUMNS) { "index.tsv columns $header expected $INDEX_COLUMNS" }
        val fixtures = mutableListOf<Fixture>()
        for (line in lines) {
            if (line.isBlank() || line.startsWith("#")) continue
            val columns = line.split('\t')
            check(columns.size == INDEX_COLUMNS.size) {
                "index row has ${columns.size} columns, expected ${INDEX_COLUMNS.size}: $line"
            }
            val name = columns[0].trim()
            if (name.isEmpty()) continue
            val file = File(dir, name)
            check(file.isFile) { "index lists missing fixture $name" }
            val fixture = parseFixture(name, file.readText())
            // The index row must agree with the fixture header and body it points at.
            check(name.removeSuffix(".tsv") == fixture.source) {
                "$name fixture source=${fixture.source} expected ${name.removeSuffix(".tsv")}"
            }
            check(columns[1].trim() == fixture.family) {
                "$name family=${columns[1]} header=${fixture.family}"
            }
            check(columns[2].trim() == fixture.sdk) {
                "$name sdk=${columns[2]} header=${fixture.sdk}"
            }
            val events = columns[3].trim().toIntOrNull()
            check(events == fixture.events.size) {
                "$name events=${columns[3]} body=${fixture.events.size}"
            }
            val surfaces = fixture.events.map { it.surface }.distinct().size
            check(columns[4].trim().toIntOrNull() == surfaces) {
                "$name surfaces=${columns[4]} body=$surfaces"
            }
            fixtures += fixture
        }
        return fixtures
    }

    private fun parseFixture(name: String, text: String): Fixture {
        var source = name
        var family = "-"
        var sdk = "-"
        val events = mutableListOf<Event>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                val value = line.substringAfter(":", "").trim()
                when (key) {
                    "source" -> source = value
                    "family" -> family = value
                    "sdk" -> sdk = value
                }
                continue
            }
            val parts = line.split('|')
            check(parts.size == 4) { "$name event has ${parts.size} fields: $line" }
            events += Event(
                surface = parts[0].trim(),
                source = sourceOf(parts[1].trim()),
                inkPx = parts[2].trim().toInt(),
                boxPx = parts[3].trim().toInt()
            )
        }
        check(events.isNotEmpty()) { "$name has no events" }
        return Fixture(name = name.removeSuffix(".tsv"), source = source, family = family, sdk = sdk, events = events)
    }

    private fun sizeOf(event: Event): IosV3Size = when (event.source) {
        IosV3SizeSource.NONE -> IosV3Size(IosV3SizeSource.NONE, 0f, "", 0, event.boxPx)
        else -> IosV3Size(event.source, event.inkPx.toFloat(), "", event.inkPx, event.boxPx)
    }

    private fun surfaceOf(name: String): IosV3Surface = when (name) {
        "home" -> IosV3Surface.HOME
        "keyguard" -> IosV3Surface.KEYGUARD
        "shade" -> IosV3Surface.SHADE
        "qs" -> IosV3Surface.QS
        else -> error("unknown surface: $name")
    }

    private fun sourceOf(name: String): IosV3SizeSource = when (name) {
        "CLOCK" -> IosV3SizeSource.CLOCK
        "STOCK_INK" -> IosV3SizeSource.STOCK_INK
        "NONE" -> IosV3SizeSource.NONE
        else -> error("unknown source: $name")
    }

    // ---------------------------------------------------------------------------------------------
    // Report
    // ---------------------------------------------------------------------------------------------

    private fun cellResult(surface: IosV3Surface, size: IosV3Size, homeHasClock: Boolean): String =
        when {
            size.source == IosV3SizeSource.NONE -> "size_none"
            surface == IosV3Surface.KEYGUARD && size.source != IosV3SizeSource.CLOCK -> "keyguard_not_clock"
            surface == IosV3Surface.KEYGUARD && size.reusedBy != KEYGUARD -> "keyguard_not_reused"
            surface == IosV3Surface.KEYGUARD && homeHasClock && size.ownerSurface != HOME ->
                "keyguard_owner_not_home"
            else -> "ok"
        }

    private fun printTable(cells: List<Cell>) {
        println("R39-KG u1208 field replay (fixture surface source inkPx owner reusedBy result)")
        for (cell in cells) {
            println(
                "${cell.fixture}\t${cell.surface}\t${cell.source}\t${cell.inkPx}\t" +
                    "${cell.owner}\t${cell.reusedBy}\t${cell.result}"
            )
        }
    }

    private fun writeMatrix(cells: List<Cell>): File {
        val file = File(projectRoot(), "build/reports/r39kg/field-u1208-size.tsv")
        file.parentFile?.mkdirs()
        val lines = ArrayList<String>(cells.size + 1)
        lines += "fixture\tsurface\tsource\tinkPx\towner\treusedBy\tresult"
        for (cell in cells) {
            lines += listOf(
                cell.fixture,
                cell.surface,
                cell.source,
                cell.inkPx.toString(),
                cell.owner,
                cell.reusedBy,
                cell.result
            ).joinToString("\t")
        }
        file.writeText(lines.joinToString("\n", postfix = "\n"))
        return file
    }

    private fun projectRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("project root (settings.gradle.kts) not found from ${System.getProperty("user.dir")}")
    }

    // ---------------------------------------------------------------------------------------------
    // Data model
    // ---------------------------------------------------------------------------------------------

    private data class Event(
        val surface: String,
        val source: IosV3SizeSource,
        val inkPx: Int,
        val boxPx: Int
    )

    private class Fixture(
        val name: String,
        val source: String,
        val family: String,
        val sdk: String,
        val events: List<Event>
    ) {
        fun lastEvent(surface: IosV3Surface): Event? =
            events.lastOrNull { it.surface == surface.name.lowercase() }
    }

    private data class Cell(
        val fixture: String,
        val surface: String,
        val source: String,
        val inkPx: Int,
        val owner: String,
        val reusedBy: String,
        val result: String
    )

    private companion object {
        const val FIXTURE_COUNT = 5
        const val HOME = "home"
        const val KEYGUARD = "keyguard"

        /** The index columns, asserted against every fixture header/body. */
        val INDEX_COLUMNS = listOf("fixture", "family", "sdk", "events", "surfaces")

        /** Final attach/applyLayout pass order. */
        val SURFACES = listOf(
            IosV3Surface.HOME,
            IosV3Surface.KEYGUARD,
            IosV3Surface.SHADE,
            IosV3Surface.QS
        )
    }
}
