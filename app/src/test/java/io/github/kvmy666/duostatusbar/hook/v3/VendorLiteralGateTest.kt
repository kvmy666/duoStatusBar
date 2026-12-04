package io.github.kvmy666.duostatusbar.hook.v3

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R31f static gate: the v3 production classification must not be vendor-gated.
 *
 * Every Kotlin file under `hook/v3` is read (comments and logs included). `DuoHook.kt` is read only
 * for its `v3Root` classification function, because the rest of that file legitimately carries the
 * family marker used by the V2/Duo routes. Evidence strings that must keep a vendor token belong in
 * tests/fixtures, never in the production classification.
 *
 * The check is case-insensitive (an `Oplus`/`oplus` or `MIUI`/`miui` spelling is the same gate). Family
 * tokens (`samsung`, `oneui`) are deliberately **not** forbidden: they live in the measured
 * capability and hide-matrix data tables (`IosV3Capability`, `IosHideMatrix`), which are evidence
 * tables, not classification gates. The tokens below are the vendor class/id literals that must never
 * drive a v3 decision.
 */
class VendorLiteralGateTest {

    private val forbidden = listOf(
        "Oplus",
        "simple_qs",
        "qs_frame",
        "panel_view_pager",
        "qs_container_area_layout",
        "qs_status_bar_container_layout",
        "MiuiStatusBatteryContainer"
    )

    @Test
    fun `v3 production classification contains no vendor literal`() {
        val v3 = productionDir("hook/v3")
        assertTrue("v3 production directory must exist: ${v3.absolutePath}", v3.isDirectory)
        val files = v3.listFiles { file -> file.isFile && file.name.endsWith(".kt") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("v3 production must contain Kotlin files", files.isNotEmpty())

        val findings = mutableListOf<String>()
        for (file in files) {
            scan(file.name, file.readText(), findings)
        }
        val duoHook = productionDir("hook").resolve("DuoHook.kt")
        if (duoHook.isFile) {
            val text = duoHook.readText()
            val start = text.indexOf("private fun v3Root(")
            if (start >= 0) {
                val end = text.indexOf("\n    /**", start + 1)
                val region = if (end > start) text.substring(start, end) else text.substring(start)
                scan("DuoHook.kt#v3Root", region, findings)
            }
        }
        // R32: the new Duo stock-battery hold is decision logic too. It must stay identity/role based
        // with no vendor literal (DuoIconHost itself keeps prose references to measured ROMs, so only
        // the new hold file is scanned in full).
        val duoStockHold = productionDir("hook").resolve("DuoStockHold.kt")
        if (duoStockHold.isFile) {
            scan(duoStockHold.name, duoStockHold.readText(), findings)
        }

        if (findings.isNotEmpty()) {
            fail(
                "vendor literal(s) in v3 production classification:\n  - " +
                    findings.joinToString("\n  - ")
            )
        }
    }

    private fun scan(name: String, text: String, findings: MutableList<String>) {
        val lines = text.lineSequence().toList()
        for (literal in forbidden) {
            lines.forEachIndexed { index, line ->
                if (line.contains(literal, ignoreCase = true)) {
                    findings += "$name:${index + 1}: $literal -> ${line.trim()}"
                }
            }
        }
    }

    /** Finds the production source directory from either the repo root or the module working dir. */
    private fun productionDir(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val tail = "src/main/java/io/github/kvmy666/duostatusbar/$relative"
        while (dir != null) {
            File(dir, "app/$tail").takeIf { it.isDirectory }?.let { return it }
            File(dir, tail).takeIf { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        return File(System.getProperty("user.dir") ?: ".", "app/$tail")
    }
}
