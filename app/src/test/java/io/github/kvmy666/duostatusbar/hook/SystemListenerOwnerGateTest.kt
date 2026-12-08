package io.github.kvmy666.duostatusbar.hook

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R39 Wave 3 static gate: every system-listener registration in production has one owner that also
 * shows up in this allow-list with its release/detach site.
 *
 * Background: a status-bar module lives inside System UI. A registration that is created but never
 * released (or created once per surface instead of once per process) leaks for the process lifetime
 * and multiplies with every bar/host/engine churn. The prior waves fixed the iOS gateway by moving
 * its four system-service listeners to a single ref-counted [io.github.kvmy666.duostatusbar.hook.v3.IosV3GatewayHub].
 *
 * The gate scans every Kotlin/Java file under `app/src/main`, masks comments and string literals (so
 * a mention in a
 * comment or a log string is not a site), and counts each registration family per file. The allow-list
 * holds the exact count measured on HEAD plus a one-line evidence string naming the owner lifetime and
 * the release site. A registration family that is not in the list, or a file whose count changed,
 * fails with `path:line: snippet -> not in owner allow-list`.
 *
 * The iOS gateway's four system-service registrations must appear only in
 * `hook/v3/IosV3GatewayHub.kt`; the [IosV3Gateway] facade must own none of them.
 */
class SystemListenerOwnerGateTest {

    /** One production registration site found by the scanner. */
    private data class Site(
        val relative: String,
        val family: String,
        val line: Int,
        val snippet: String,
    ) {
        val key: String get() = "$relative::$family"
    }

    /** Allow-list entry: the exact occurrence count for one (file, family) and its owner evidence. */
    private data class Allow(
        val relative: String,
        val family: String,
        val count: Int,
        val evidence: String,
    ) {
        val key: String get() = "$relative::$family"
        fun describe(): String = "$relative [$family x$count] -> $evidence"
    }

    // ---- detector ------------------------------------------------------------------------------

    /** A registration family and the text that it must ignore (a release/reset/sticky one-shot). */
    private class Family(
        val name: String,
        val call: Regex,
        val exempt: Regex? = null,
        val declarationOnly: Boolean = false,
    )

    private val families = listOf(
        // A real registration call. `fun registerReceiver(` / `override fun registerReceiver(` are
        // interface/override declarations, not sites; they are filtered below.
        Family("registerReceiver", Regex("""\bregisterReceiver\s*\("""),
            exempt = Regex("""\bregisterReceiver\s*\(\s*null\b""")),
        // A one-shot `registerReceiver(null, ...)` sticky read is exempt: it registers nothing.
        Family("registerDefaultNetworkCallback", Regex("""\bregisterDefaultNetworkCallback\s*\(""")),
        Family("registerNetworkCallback", Regex("""\bregisterNetworkCallback\s*\(""")),
        Family("requestNetwork", Regex("""\brequestNetwork\s*\(""")),
        Family("addOnSubscriptionsChangedListener", Regex("""\baddOnSubscriptionsChangedListener\s*\(""")),
        Family("registerTelephonyCallback", Regex("""\bregisterTelephonyCallback\s*\(""")),
        Family("registerContentObserver", Regex("""\bregisterContentObserver\s*\(""")),
        Family("registerListener", Regex("""\bregisterListener\s*\(""")),
        Family("registerCallback", Regex("""\bregisterCallback\s*\(""")),
        Family("registerComponentCallbacks", Regex("""\bregisterComponentCallbacks\s*\(""")),
        Family("registerDisplayListener", Regex("""\bregisterDisplayListener\s*\(""")),
        Family("setOnImageAvailableListener", Regex("""\bsetOnImageAvailableListener\s*\("""),
            exempt = Regex("""\bsetOnImageAvailableListener\s*\(\s*null\b""")),
        Family("FileObserver", Regex("""\bFileObserver\s*\(""")),
        // The view-listener family: addOnLayoutChangeListener / addOnAttachStateChangeListener /
        // ViewTreeObserver addOnPreDrawListener / addOnGlobalLayoutListener / ... . The specific
        // SubscriptionsChanged listener is its own family above, so it is excluded here.
        Family("addOnViewListener", Regex("""\baddOn(?!SubscriptionsChanged)[A-Za-z]*Listener\s*\(""")),
        // The bare listener families. `addListener(` is an in-process listener list here (not a
        // system registration), so only its declaration is a site; a receiver-qualified call such as
        // `source.addListener(x)` is the use of that one owner and is not double-counted. `listen(`
        // has no production owner yet; a real site must be added to the allow-list below.
        Family("addListener", Regex("""\baddListener\s*\("""), declarationOnly = true),
        Family("listen", Regex("""\blisten\s*\(""")),
    )

    /** `fun registerReceiver(` / `override fun registerReceiver(` prefix; a declaration, not a site. */
    private val declarationPrefix = Regex("""\bfun\s*$""")

    /**
     * Scans [source] as if it were the production file [relative]. Comments and string literals are
     * masked first, so only code can produce a site; line numbers and the reported snippet come from
     * the original text.
     */
    private fun detect(relative: String, source: String): List<Site> {
        val masked = mask(source)
        val lines = source.lines()
        val sites = mutableListOf<Site>()
        for (family in families) {
            for (match in family.call.findAll(masked)) {
                val start = match.range.first
                if (family.name == "registerReceiver") {
                    val lineStart = masked.lastIndexOf('\n', start - 1) + 1
                    val prefix = masked.substring(lineStart, start)
                    if (declarationPrefix.containsMatchIn(prefix)) continue
                }
                if (family.declarationOnly) {
                    // Only a declaration (`fun addListener(`) is a site; a call is a use of that owner.
                    val lineStart = masked.lastIndexOf('\n', start - 1) + 1
                    val prefix = masked.substring(lineStart, start)
                    if (!declarationPrefix.containsMatchIn(prefix)) continue
                }
                if (family.exempt != null && family.exempt.find(masked.substring(start))
                        ?.range?.first == 0
                ) {
                    continue
                }
                val line = masked.substring(0, start).count { it == '\n' } + 1
                sites += Site(relative, family.name, line, lines.getOrNull(line - 1)?.trim().orEmpty())
            }
        }
        return sites
    }

    /**
     * Replaces every comment and string/char literal body with spaces, preserving newlines so a match
     * index still maps to the source line. This is the same state machine the other static gates use.
     */
    private fun mask(text: String): String {
        val out = StringBuilder(text.length)
        var state = CODE
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (state) {
                CODE -> when {
                    text.startsWith("//", i) -> { out.append("  "); i += 2; state = LINE_COMMENT }
                    text.startsWith("/*", i) -> { out.append("  "); i += 2; state = BLOCK_COMMENT }
                    text.startsWith("\"\"\"", i) -> { out.append("   "); i += 3; state = RAW_STRING }
                    c == '"' -> { out.append(' '); i += 1; state = STRING }
                    c == '\'' -> { out.append(' '); i += 1; state = CHAR }
                    else -> { out.append(c); i += 1 }
                }
                LINE_COMMENT -> {
                    if (c == '\n') { out.append('\n'); state = CODE } else out.append(' ')
                    i += 1
                }
                BLOCK_COMMENT -> {
                    if (text.startsWith("*/", i)) { out.append("  "); i += 2; state = CODE }
                    else { if (c == '\n') out.append('\n') else out.append(' '); i += 1 }
                }
                STRING -> when {
                    c == '\\' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') { out.append('\n'); i += 2 }
                        else { out.append("  "); i += 2 }
                    }
                    c == '"' -> { out.append(' '); i += 1; state = CODE }
                    else -> { if (c == '\n') out.append('\n') else out.append(' '); i += 1 }
                }
                RAW_STRING -> {
                    if (text.startsWith("\"\"\"", i)) { out.append("   "); i += 3; state = CODE }
                    else { if (c == '\n') out.append('\n') else out.append(' '); i += 1 }
                }
                CHAR -> when {
                    c == '\\' -> { out.append("  "); i += 2 }
                    c == '\'' -> { out.append(' '); i += 1; state = CODE }
                    else -> { if (c == '\n') out.append('\n') else out.append(' '); i += 1 }
                }
            }
        }
        return out.toString()
    }

    // ---- production scan -----------------------------------------------------------------------

    private fun findProjectRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException(
            "project root (settings.gradle.kts) not found from ${System.getProperty("user.dir")}"
        )
    }

    private val packageBase = "java/io/github/kvmy666/duostatusbar/"

    private fun scanProduction(): List<Site> {
        val root = findProjectRoot()
        val main = File(root, "app/src/main")
        assertTrue("production source must exist: ${main.absolutePath}", main.isDirectory)
        val files = main.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
            .filter { file -> file.relativeTo(root).invariantSeparatorsPath.split('/').none { it == "build" } }
            .sortedBy { it.path }
            .toList()
        assertTrue("production source must contain Kotlin/Java files", files.isNotEmpty())
        val sites = mutableListOf<Site>()
        for (file in files) {
            val mainRelative = file.relativeTo(main).invariantSeparatorsPath
            val relative = mainRelative.removePrefix(packageBase)
            sites += detect(relative, file.readText(Charsets.UTF_8))
        }
        return sites
    }

    // ---- allow-list (measured on HEAD; each entry names lifetime + release/detach) --------------

    private val allow = listOf(
        // The iOS gateway: four system services, one owner, ref-counted by subscribers, released by
        // the last unsubscribe / context change (unregisterAll).
        Allow("hook/v3/IosV3GatewayHub.kt", "registerReceiver", 1,
            "IosV3GatewayHub (process singleton, SystemUI): registerBatteryReceiver L191; " +
                "released by unregisterBatteryReceiver L378 on last subscriber (unsubscribe L108 / " +
                "detachForContextChange L144)"),
        Allow("hook/v3/IosV3GatewayHub.kt", "registerDefaultNetworkCallback", 1,
            "IosV3GatewayHub: registerNetwork L233; released by unregisterNetwork L393 on last " +
                "subscriber"),
        Allow("hook/v3/IosV3GatewayHub.kt", "addOnSubscriptionsChangedListener", 1,
            "IosV3GatewayHub: registerSubscriptions L266; released by removeOnSubscriptionsChangedListener " +
                "L408 on last subscriber"),
        Allow("hook/v3/IosV3GatewayHub.kt", "registerTelephonyCallback", 1,
            "IosV3GatewayHub: registerTelephonyFor L352 (capped to active SIMs); released by " +
                "unregisterTelephonyCallback L422 (refreshTelephony L275 / unregisterAll)"),

        // Duo state/monitor: one per DuoRuntime instance in SystemUI, started/stopped with the runtime.
        Allow("hook/DuoStateMonitor.kt", "registerReceiver", 1,
            "DuoStateMonitor (SystemUI, starts/stops with DuoRuntime L289): register L440 after an " +
                "explicit unregister L415; released in stop() L472"),
        Allow("hook/DuoStateMonitor.kt", "registerContentObserver", 1,
            "DuoStateMonitor: watchMobileData L479; released by unwatchMobileData L493 (stop L470)"),
        Allow("hook/DuoState.kt", "registerReceiver", 2,
            "DuoState (SystemUI, DuoRuntime L133): Sources.registerReceiver delegate L135 -> " +
                "RealSources platform call L556; stop() L159 / unregister L560"),
        Allow("hook/DuoState.kt", "registerContentObserver", 1,
            "DuoState: watchMobileData L420; released by unwatchMobileData L435 (stop L150)"),

        // Settings bridge: one receiver per process, guarded by bridgeRegistered.
        Allow("hook/DuoSettingsClient.kt", "registerReceiver", 1,
            "DuoSettingsClient (SystemUI process bridge): ensureBridge L410 guarded by " +
                "bridgeRegistered L404; process lifetime, no unregister needed"),

        // DuoHook: settings receiver + one-shot hooks installed once per process.
        Allow("hook/DuoHook.kt", "registerReceiver", 1,
            "DuoHook.start L1454 -> hookSettingsChanges L1716 (registered before the enable gate); " +
                "process lifetime, one receiver per process"),
        Allow("hook/DuoHook.kt", "registerComponentCallbacks", 1,
            "DuoHook.hookOrientation L1745 under installHooksOnce L1147 (AtomicBoolean once per " +
                "process); ComponentCallbacks has no unregister, process lifetime"),
        Allow("hook/DuoHook.kt", "registerDisplayListener", 1,
            "DuoHook.hookOrientation L1753 under installHooksOnce L1147 (once per process); process " +
                "lifetime"),
        Allow("hook/DuoHook.kt", "addOnViewListener", 3,
            "DuoHook: deferred iOS pre-draw L675 removed L626/L648/L664; status-bar layout L2028 " +
                "removed L2001/L2013; shade layout L2362 removed L2306"),

        // Screenshot watcher: one FileObserver per existing directory, stopped and cleared.
        Allow("hook/ScreenshotWatcher.kt", "FileObserver", 1,
            "ScreenshotWatcher.start L31 (one per existing screenshot dir); stopWatching + clear in " +
                "stop() L61-65 (DuoStateMonitor.stop L471)"),

        // Offscreen Rive: one ImageReader listener, nulled on release.
        Allow("hook/DuoRiveOffscreen.kt", "setOnImageAvailableListener", 1,
            "DuoRiveOffscreen: ImageReader listener L463; nulled on release L648"),

        // Per-attach view listeners: every owner removes its exact listener instance on detach.
        Allow("hook/DuoStockHold.kt", "addOnViewListener", 1,
            "DuoStockHold per-adopted-view listener L199; removed in restore L248"),
        // R41-C U8: one re-show listener per owned stock leaf, owned by the hider / DuoHideHold.
        Allow("hook/v3/IosV3HideRoute.kt", "addOnViewListener", 1,
            "IosV3ViewHider.registerHideListener (one per owned leaf); removed by " +
                "removeAllHideListeners in restoreAll (and before a vendor_fight restore)"),
        Allow("hook/DuoHideProof.kt", "addOnViewListener", 1,
            "DuoHideHold.install (one per owned leaf); removed per container by " +
                "DuoHideHold.release (stop/drop/reapply) and releaseAll at runtime stop"),
        Allow("hook/v3/IosV3BatteryHold.kt", "addOnViewListener", 2,
            "IosV3BatteryHold: proof waiter L199 removed on check L238; re-apply listener L271 " +
                "removed in release L88"),
        Allow("hook/v3/IosV3Engine.kt", "addOnViewListener", 1,
            "IosV3Engine.HostProof listener L1744 removed on emit L1789"),
        Allow("hook/v3/IosV3RowWatcher.kt", "addOnViewListener", 2,
            "IosV3RowWatcher: row + block listeners L48/L49 removed by detach L53/L54"),
        Allow("hook/DuoProbe.kt", "addOnViewListener", 1,
            "DuoProbe debug probe (enabled=false default; DuoRuntime L958 gates the caller): battery " +
                "listener L359 removed by removeOnLayoutChangeListener L784 / unregisterRow L478"),
        // DuoRuntime: one shared layout listener instance on each adopted host row and the status-bar
        // root; removed in unwatchAllLayouts (stop) and dropStale.
        Allow("hook/DuoRuntime.kt", "addOnViewListener", 1,
            "DuoRuntime size watcher (one instance): watchLayout L674 added per adopted row + bar root; " +
                "removed by unwatchLayout/unwatchAllLayouts on stop and dropStale"),

        // R41-B1: the screen-on draw sampler, one process-lifetime registration.
        Allow("hook/diag/SurfaceFacts.kt", "registerReceiver", 1,
            "process singleton, registered once from SurfaceFacts.ensureMonitor, SystemUI process " +
                "lifetime, no framework handle retained"),

        // In-process listener list: not a system registration. The definition is the only owner and
        // every returned Handle removes its exact callback; stop() clears the list.
        Allow("hook/v3/IosV3StateSource.kt", "addListener", 1,
            "IosV3StateSource (in-process listener list, not a system registration): addListener L72 " +
                "returns a Handle whose remove() L74 drops the exact listener; stop() L67 clears all"),
    )

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    fun `every system listener registration belongs to an allow-listed owner`() {
        val sites = scanProduction()
        val allowByKey = allow.associateBy { it.key }
        val findings = mutableListOf<String>()

        // No unlisted (path, family), and no count that differs from the measured allow-list.
        for ((key, group) in sites.groupBy { it.key }) {
            val allowed = allowByKey[key]
            if (allowed == null) {
                for (site in group) findings += "${site.relative}:${site.line}: ${site.snippet} -> not in owner allow-list"
            } else if (group.size > allowed.count) {
                for (site in group) {
                    findings += "${site.relative}:${site.line}: ${site.snippet} -> not in owner allow-list " +
                        "(allowed ${allowed.count} for ${allowed.family}, found ${group.size})"
                }
            }
        }
        // An allow entry that no longer matches its measured count is stale and must be updated too.
        for (allowed in allow) {
            val found = sites.count { it.key == allowed.key }
            if (found < allowed.count) {
                findings += "${allowed.relative}: allow-list expects ${allowed.count} ${allowed.family} " +
                    "but only $found remain -> update the owner allow-list"
            }
        }

        if (findings.isNotEmpty()) {
            fail(
                "system-listener registration(s) outside the owner allow-list:\n  - " +
                    findings.joinToString("\n  - ")
            )
        }
    }

    @Test
    fun `ios gateway system listeners are owned only by IosV3GatewayHub`() {
        val sites = scanProduction()
        val hub = "hook/v3/IosV3GatewayHub.kt"
        val facade = "hook/v3/IosV3Gateway.kt"
        val gatewayFamilies = setOf(
            "registerReceiver",
            "registerDefaultNetworkCallback",
            "addOnSubscriptionsChangedListener",
            "registerTelephonyCallback",
        )

        // The facade delegates to the hub and must never register a system listener itself.
        val facadeSites = sites.filter { it.relative == facade && it.family in gatewayFamilies }
        assertTrue(
            "IosV3Gateway.kt must not register system listeners directly; the hub owns them:\n  - " +
                facadeSites.joinToString("\n  - ") { "${it.relative}:${it.line}: ${it.snippet}" },
            facadeSites.isEmpty()
        )

        // The hub owns exactly one of each.
        for (family in gatewayFamilies) {
            assertEquals(
                "$family must be registered exactly once in $hub",
                1,
                sites.count { it.relative == hub && it.family == family }
            )
        }

        // Three families are iOS-only; a stray one anywhere else is a second owner.
        val exclusive = setOf(
            "registerDefaultNetworkCallback",
            "addOnSubscriptionsChangedListener",
            "registerTelephonyCallback",
        )
        val stray = sites.filter { it.family in exclusive && it.relative != hub }
        assertTrue(
            "iOS gateway system listener(s) outside $hub:\n  - " +
                stray.joinToString("\n  - ") { "${it.relative}:${it.line}: ${it.snippet}" },
            stray.isEmpty()
        )
    }

    @Test
    fun `detector finds a new site and ignores comments and strings`() {
        val source = buildString {
            appendLine("class Demo {")
            appendLine("    // ctx.registerReceiver(receiver, filter)")
            appendLine("    /* view.addOnLayoutChangeListener(listener) */")
            appendLine("    val s = \"registerContentObserver registerTelephonyCallback\"")
            appendLine("    fun real(ctx: Context, view: View) {")
            appendLine("        ctx.registerReceiver(receiver, filter)")
            appendLine("        ctx.contentResolver.registerContentObserver(uri, true, observer)")
            appendLine("        view.addOnLayoutChangeListener(listener)")
            appendLine("    }")
            appendLine("    fun decl(ctx: Context, r: BroadcastReceiver, f: IntentFilter)")
            appendLine("}")
        }

        val baseline = detect("Demo.kt", source)
        assertEquals(
            "only the three real calls are sites",
            setOf("registerReceiver", "registerContentObserver", "addOnViewListener"),
            baseline.map { it.family }.toSet()
        )
        assertEquals(1, baseline.count { it.family == "registerReceiver" })
        assertEquals(
            "the receiver line must be resolved",
            6,
            baseline.first { it.family == "registerReceiver" }.line
        )
        assertEquals(7, baseline.first { it.family == "registerContentObserver" }.line)
        assertEquals(8, baseline.first { it.family == "addOnViewListener" }.line)

        // A newly added registration is detected: this is what turns the gate red.
        val grown = source + buildString {
            appendLine("class More {")
            appendLine("    fun x(tm: TelephonyManager) {")
            appendLine("        tm.registerTelephonyCallback(executor, callback)")
            appendLine("    }")
            appendLine("}")
        }
        val after = detect("Demo.kt", grown)
        assertEquals(1, after.count { it.family == "registerTelephonyCallback" })
        assertEquals(baseline.size + 1, after.size)

        // Declarations and one-shot sticky/null reads are not registrations.
        assertTrue(
            "a `fun registerReceiver` declaration is not a site",
            detect(
                "Decl.kt",
                "interface S { fun registerReceiver(ctx: Context, r: BroadcastReceiver, f: IntentFilter) }\n"
            ).isEmpty()
        )
        assertTrue(
            "a `registerReceiver(null, ...)` sticky read is exempt",
            detect(
                "Sticky.kt",
                "fun f(ctx: Context) { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }\n"
            ).none { it.family == "registerReceiver" }
        )
        assertTrue(
            "a `setOnImageAvailableListener(null, null)` reset is exempt",
            detect(
                "Reset.kt",
                "fun f(rd: ImageReader) { rd.setOnImageAvailableListener(null, null) }\n"
            ).none { it.family == "setOnImageAvailableListener" }
        )

        // `addListener(` is declaration-scoped: the in-process owner is a site, its call is the use of
        // that owner (not a second registration). `listen(` is a plain call family.
        val listenerSites = detect(
            "Listen.kt",
            buildString {
                appendLine("class L {")
                appendLine("    fun addListener(cb: () -> Unit) { }")
                appendLine("    fun use(src: L) { src.addListener { } }")
                appendLine("    fun watch(h: Handler) { h.listen(probe) }")
                appendLine("}")
            }
        )
        assertEquals(
            "only the declaration is an addListener site",
            1,
            listenerSites.count { it.family == "addListener" }
        )
        assertEquals(2, listenerSites.first { it.family == "addListener" }.line)
        assertEquals(1, listenerSites.count { it.family == "listen" })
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
