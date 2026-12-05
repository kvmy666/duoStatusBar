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
        // R32/R36b: the Duo runtime side is decision logic too and must stay identity/role based with
        // no vendor literal. The legacy injected host is deleted in P2e; these are the files that
        // replaced it.
        for (name in duoDecisionFiles) {
            val duo = productionDir("hook").resolve(name)
            if (duo.isFile) scan(duo.name, duo.readText(), findings)
        }

        if (findings.isNotEmpty()) {
            fail(
                "vendor literal(s) in v3 production classification:\n  - " +
                    findings.joinToString("\n  - ")
            )
        }
    }

    /**
     * R33: the whole `hook` package, not only `hook/v3`, must keep vendor tokens inside the measured
     * evidence tables. Every Kotlin file under `hook` is scanned; `//` and `/* */` comments are
     * skipped. A quoted literal is a finding when one of [vendorTokens] stands as its own word
     * (case-insensitive). CamelCase is one word: `MiuiStatusBatteryContainer` matches `Miui`, while
     * `honored` does not match `honor` and `oxygenos` does not match `oxygen`.
     */
    @Test
    fun `whole hook package keeps vendor literals in evidence tables only`() {
        val hook = productionDir("hook")
        assertTrue("hook production directory must exist: ${hook.absolutePath}", hook.isDirectory)
        val files = hook.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .sortedBy { it.path }
            .toList()
        assertTrue("hook production must contain Kotlin files", files.isNotEmpty())

        val findings = mutableListOf<String>()
        for (file in files) {
            val relative = file.relativeTo(hook).path.replace('\\', '/')
            if (isVendorAllowed(relative)) continue
            for ((line, literal) in quotedStrings(file.readText())) {
                val token = vendorTokenIn(literal) ?: continue
                findings += "$relative:$line: $token -> \"$literal\""
            }
        }
        if (findings.isNotEmpty()) {
            fail(
                "vendor classification literal(s) outside the measured evidence tables:\n  - " +
                    findings.joinToString("\n  - ")
            )
        }
    }

    /**
     * Path allowlist, relative to `hook/`. These files are measured evidence/profile data or carry
     * real framework class names; every other hook file must keep vendor tokens out of its literals.
     */
    private fun isVendorAllowed(relative: String): Boolean =
        relative.startsWith("rom/") || relative in allowedVendorFiles

    private val allowedVendorFiles = setOf(
        "IconContainerHooks.kt",
        "Diag.kt",
        // The Application.onCreate hook list names a real SystemUI application class. DuoHook is owned
        // elsewhere; the existing v3Root/DuoStockHold tests still guard its classification decisions.
        "DuoHook.kt",
        // v3 measured evidence tables; the existing test already excludes their family tokens.
        "v3/IosHideMatrix.kt",
        "v3/IosV3Capability.kt"
    )

    /** The Duo decision/state files; the first test scans each in full for the vendor id/class gate. */
    private val duoDecisionFiles = listOf(
        "DuoStockHold.kt",
        "DuoRuntime.kt",
        "DuoClipLedger.kt",
        "DuoStateHost.kt",
        "DuoIgnoredSlots.kt"
    )

    private val vendorTokens = listOf(
        "oxygenos", "oneplus", "oxygen", "oplus", "miui", "hyperos",
        "coloros", "samsung", "vivo", "honor", "motorola", "nothing"
    )

    /** The first vendor token that stands as its own word in [literal], or null. */
    private fun vendorTokenIn(literal: String): String? {
        val lower = literal.lowercase()
        for (token in vendorTokens) {
            var index = lower.indexOf(token)
            while (index >= 0) {
                val before = if (index > 0) literal[index - 1] else null
                val after = if (index + token.length < literal.length) literal[index + token.length] else null
                val startOk = before == null || !before.isLetter()
                val endOk = after == null || !after.isLowerCase()
                if (startOk && endOk) return token
                index = lower.indexOf(token, index + 1)
            }
        }
        return null
    }

    /** Every double-quoted literal with its 1-based opening line; comments and chars are skipped. */
    private fun quotedStrings(text: String): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        val buffer = StringBuilder()
        var state = CODE
        var line = 1
        var startLine = 1
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (state) {
                CODE -> when {
                    text.startsWith("//", i) -> { state = LINE_COMMENT; i += 2 }
                    text.startsWith("/*", i) -> { state = BLOCK_COMMENT; i += 2 }
                    text.startsWith("\"\"\"", i) -> {
                        state = RAW_STRING; startLine = line; buffer.setLength(0); i += 3
                    }
                    c == '"' -> { state = STRING; startLine = line; buffer.setLength(0); i += 1 }
                    c == '\'' -> { state = CHAR; i += 1 }
                    else -> { if (c == '\n') line += 1; i += 1 }
                }
                LINE_COMMENT -> {
                    if (c == '\n') { line += 1; state = CODE }
                    i += 1
                }
                BLOCK_COMMENT -> {
                    if (text.startsWith("*/", i)) { state = CODE; i += 2 }
                    else { if (c == '\n') line += 1; i += 1 }
                }
                STRING -> when {
                    c == '\\' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') line += 1
                        i += 2
                    }
                    c == '"' -> { result += startLine to buffer.toString(); state = CODE; i += 1 }
                    else -> { if (c == '\n') line += 1; buffer.append(c); i += 1 }
                }
                RAW_STRING -> {
                    if (text.startsWith("\"\"\"", i)) {
                        result += startLine to buffer.toString(); state = CODE; i += 3
                    } else { if (c == '\n') line += 1; buffer.append(c); i += 1 }
                }
                CHAR -> when {
                    c == '\\' -> i += 2
                    c == '\'' -> { state = CODE; i += 1 }
                    else -> { if (c == '\n') line += 1; i += 1 }
                }
            }
        }
        return result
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

    private companion object {
        const val CODE = 0
        const val LINE_COMMENT = 1
        const val BLOCK_COMMENT = 2
        const val STRING = 3
        const val RAW_STRING = 4
        const val CHAR = 5
    }
}
