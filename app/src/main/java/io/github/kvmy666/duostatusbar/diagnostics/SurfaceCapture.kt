package io.github.kvmy666.duostatusbar.diagnostics

/**
 * R37: the System UI status-bar surfaces as the running System UI itself describes them, read without the
 * module.
 *
 * The module's own dump carries a view tree only after it attached. On the phone that fails (the module
 * never loaded, never found its host, or could not reach the app's provider) the report had no picture of
 * the vendor's status bar at all, so the next fix was a guess. System UI's own `dumpsys` prints a
 * `View Hierarchy:` block for each window root it owns (measured on OxygenOS 16: the status-bar window
 * and the notification-shade window, which holds the keyguard bar and the QS header). Shell (Shizuku) and
 * root can both run it. Other ROMs are UNVERIFIED: a ROM that prints no such block gets an explicit
 * `empty` section, never a silent gap.
 *
 * Everything here is pure, so the parsing and the privacy rules are JVM-tested:
 *  - only view lines are kept (class, visibility, bounds, id, alpha); a view's `toString` payload beyond
 *    that (notification keys, tags, text) never reaches the report;
 *  - the window list keeps System UI's own windows only, never another app's window title;
 *  - every output is bounded, and a cut is visible.
 */
internal object SurfaceCapture {

    const val VIEW_TITLE = "systemui view hierarchy"
    const val WINDOWS_TITLE = "systemui windows"

    /** Section markers inside the raw capture; the parser splits on them. */
    const val VIEW_MARKER = "=== systemui view hierarchy (raw) ==="
    const val WINDOWS_MARKER = "=== systemui windows (raw) ==="

    /** The marker the shell prints in front of every extracted `View Hierarchy:` block. */
    const val BLOCK_MARKER = "@@ view hierarchy"

    /**
     * The whole privileged call, root or Shizuku, is abandoned after this (M10). Each dumpsys is bounded
     * again by toybox `timeout` (10 s + 5 s) where present, so the outer bound covers both.
     */
    const val TIMEOUT_SECONDS = 20L

    /** Raw lines kept per `View Hierarchy:` block by the shell, so a huge shade tree cannot flood it. */
    const val MAX_RAW_BLOCK_LINES = 3_000

    /**
     * Raw bytes kept for all view blocks. The Shizuku route returns the output as one binder String, and a
     * reply near 1 MB fails with TransactionTooLarge; 240 KB of ASCII stays well under it. Blocks are
     * printed smallest first (the status-bar window on the measured ROM), so the cut lands in the shade.
     */
    const val MAX_RAW_VIEW_BYTES = 240_000
    const val MAX_RAW_WINDOW_LINES = 1_500

    /** Report budgets for the compacted sections. */
    const val MAX_VIEW_CHARS = 60_000
    const val MAX_WINDOW_CHARS = 6_000

    /** Deeper views are counted, not printed. */
    const val MAX_DEPTH = 28

    const val SYSTEM_UI = "com.android.systemui"

    /** Shell-side notes inside a block: views the shell did not pass on, and lines it cut. */
    const val HIDDEN_NOTE = "@@ hidden "
    const val CUT_NOTE = "@@ cut "

    /**
     * The awk program that reduces System UI's dumpsys (megabytes) to its `View Hierarchy:` blocks.
     *
     * Measured on OxygenOS 16 (`.pm/evidence/gate/p152/.../tree-off-home.txt`): the shade block is about
     * 5 000 lines, and a messaging notification's custom `toString` continues on lines that start with
     * `[super:` at an indentation *below* the block's own (they carry the sender's name). Those lines are
     * dropped and never end the block; a block ends at a blank line or the first other line at or below
     * the `View Hierarchy:` indentation. A GONE view's subtree and a notification row's children
     * (notification content) are counted, not passed on. The blocks are printed smallest first at the
     * end, so the byte cap that follows can only cut the largest one. No single quote appears here, so the
     * program survives the `sh -c` quoting.
     */
    internal val AWK_VIEWS: String = """
        function ind(s) { match(s, /^ */); return RLENGTH }
        BEGIN { nb = 0; inb = 0; skip = -1 }
        /View Hierarchy:[ \t]*${'$'}/ { nb++; inb = 1; base = ind(${'$'}0); n[nb] = 0; hid[nb] = 0; cut[nb] = 0; skip = -1; next }
        inb && length(${'$'}0) == 0 { inb = 0 }
        inb {
          d = ind(${'$'}0)
          if (substr(${'$'}0, d + 1, 1) == "[") { hid[nb]++; next }
          if (d <= base) { inb = 0 } else {
            if (skip >= 0 && d > skip) { hid[nb]++; next }
            skip = -1
            if (${'$'}0 ~ /\{[0-9a-f]+ G/ || ${'$'}0 ~ /ExpandableNotificationRow\{/) skip = d
            s = ${'$'}0; sub(/ viewInfo = .*${'$'}/, "", s)
            if (n[nb] < M) { n[nb]++; buf[nb, n[nb]] = substr(s, 1, 400) } else { cut[nb]++ }
            next
          }
        }
        NR <= 3 && /ermission|find service/ { print }
        END {
          for (r = 1; r <= nb; r++) {
            best = 0
            for (k = 1; k <= nb; k++) if (!done[k] && (best == 0 || n[k] < n[best])) best = k
            done[best] = 1
            print "$BLOCK_MARKER"
            for (i = 1; i <= n[best]; i++) print buf[best, i]
            if (hid[best] > 0) print "$HIDDEN_NOTE" hid[best]
            if (cut[best] > 0) print "$CUT_NOTE" cut[best]
          }
        }
    """.trimIndent()

    /**
     * The shell side: the reduced `View Hierarchy:` blocks of System UI's dumpsys, then the window list
     * lines. Each dumpsys is bounded by toybox `timeout` when present, and the whole call is bounded again
     * by [TIMEOUT_SECONDS] in the caller. Read-only: up to three dumpsys calls (the service form, one
     * fallback, the window list), nothing else.
     */
    fun script(systemUi: String = SYSTEM_UI): String = buildString {
        appendLine("TV=''")
        appendLine("TW=''")
        appendLine("if command -v timeout >/dev/null 2>&1; then TV='timeout 10'; TW='timeout 5'; fi")
        appendLine("echo '$VIEW_MARKER'")
        // Measured component form: `.pm/duo-gate-module-152/gate.sh:109` runs
        // `dumpsys activity service $SUI/.SystemUIService`; the bare package returns no view tree.
        // One bounded fallback: when that service class is absent/renamed, the bare package still prints
        // a tree on the ROMs that expose it, so the report keeps the vendor tree instead of losing it.
        append("V=\$(\$TV dumpsys activity service ").append(systemUi).append("/.SystemUIService 2>&1)")
        appendLine()
        appendLine("case \"\$V\" in")
        appendLine("*'View Hierarchy:'*) printf '%s\\n' \"\$V\" ;;")
        append("*) \$TV dumpsys activity service ").append(systemUi).appendLine(" 2>&1 ;;")
        append("esac | awk -v M=").append(MAX_RAW_BLOCK_LINES).append(" '")
        append(AWK_VIEWS)
        appendLine("' | head -c $MAX_RAW_VIEW_BYTES")
        appendLine("echo")
        appendLine("echo '$WINDOWS_MARKER'")
        append("\$TW dumpsys window windows 2>&1 | grep -a -E ")
        append("'^  Window #|package=| ty=|^    Frames:|mViewVisibility=|^    isVisible=|ermission'")
        append(" | head -n $MAX_RAW_WINDOW_LINES")
    }

    /** One parsed view line. [parsed] is false for a custom `toString` the parser only named. */
    internal data class Node(
        val depth: Int,
        val className: String,
        val visibility: Char?,
        val bounds: String?,
        val id: String?,
        val alpha: String?,
        val slot: String?,
        val state: String?,
        val parsed: Boolean
    )

    /** `class{hash VFLAGS PFLAGS l,t-r,b #hexid pkg:id/name alpha=…`, as `View.toString` prints it. */
    private val VIEW = Regex(
        """([A-Za-z_][\w.$]*)\{[0-9a-f]+ (\S{9}) \S{8} (-?\d+,-?\d+--?\d+,-?\d+)(?: #[0-9a-f]+)?(?: ([\w.]+:id/[\w.]+|id/[\w.]+))?(?: alpha=([\d.]+))?"""
    )
    /**
     * A custom `toString` is named only when it starts like a class: a dotted name, or a capitalised
     * simple name, directly followed by `(` or `{` and a `key=` field (`StatusBarIconView(slot='wifi' …`).
     * Any other line is payload (a continued message, a sender, a key) and is dropped, so free text cannot
     * become a "class".
     */
    private val LEADING_CLASS = Regex("""^([A-Za-z_][\w$]*(?:\.[A-Za-z_][\w$]*)*)[({]\s*[\w.]+\s*[=:]""")
    /**
     * A slot is a fixed lowercase vocabulary token; a package, URL or email (dots, slashes, `@`) never
     * matches, so such a value cannot reach the report.
     */
    private val SLOT = Regex("""slot='([a-z_]{1,32})'""")
    private val STATE = Regex("""visibleState=([A-Z_]+)""")

    /** Parses one trimmed view line; null for a line that names no class. */
    internal fun parseNode(depth: Int, line: String): Node? {
        // `super:` prefixes the platform part of a custom toString (MessagingLayout); the view is the same.
        val text = line.trim().removePrefix("super:")
        if (text.isEmpty() || text.startsWith("@@") || text.startsWith("[")) return null
        val slot = SLOT.find(text)?.groupValues?.get(1)
        val state = STATE.find(text)?.groupValues?.get(1)
        // A regular view prints its own toString at the start; a custom toString may embed it after
        // `viewString=`. Either way the regular part is the trustworthy one.
        val atStart = VIEW.find(text)?.takeIf { it.range.first == 0 }
        val embedded = if (atStart == null) {
            text.indexOf("viewString=").takeIf { it >= 0 }?.let { VIEW.find(text, it) }
        } else {
            null
        }
        val view = atStart ?: embedded
        if (view != null) {
            val g = view.groupValues
            val id = g[4].takeIf { it.isNotEmpty() }?.let { raw ->
                val name = raw.substringAfter("id/")
                if (raw.startsWith("android:")) "android:$name" else name
            }
            return Node(
                depth = depth,
                className = g[1],
                visibility = g[2].firstOrNull(),
                bounds = g[3],
                id = id,
                alpha = g[5].takeIf { it.isNotEmpty() },
                slot = slot,
                state = state,
                parsed = true
            )
        }
        /**
         * A custom `toString` is named only with evidence that it is a view line: a matched slot, a
         * visibleState, or an embedded `viewString=`. Free text never satisfies this, so it stays payload.
         */
        if (slot == null && state == null && !text.contains("viewString=")) return null
        val cls = LEADING_CLASS.find(text)?.groupValues?.get(1) ?: return null
        if ('.' !in cls && !cls.first().isUpperCase()) return null
        return Node(depth, cls, null, null, null, null, slot, state, parsed = false)
    }

    /** One rendered node: no hash, no flags beyond V/I/G, no payload. */
    internal fun renderNode(node: Node, goneChildren: Int = 0): String = buildString {
        append("  ".repeat(node.depth.coerceAtLeast(0)))
        append(node.className)
        node.slot?.let { append(" slot=").append(it) }
        node.state?.let { append(" state=").append(it) }
        node.visibility?.let { append(" vis=").append(it) }
        node.bounds?.let { append(' ').append(it) }
        node.id?.let { append(" id=").append(it) }
        node.alpha?.takeIf { it != "1.0" }?.let { append(" alpha=").append(it) }
        if (!node.parsed) append(" (custom)")
        if (goneChildren > 0) append(" (+").append(goneChildren).append(" under gone)")
    }

    /**
     * One raw `View Hierarchy:` block: its view lines (indentation kept), the lines the shell counted but
     * did not pass on ([hidden]: GONE subtrees, notification content, continuation lines) and the lines it
     * cut past [MAX_RAW_BLOCK_LINES].
     */
    internal data class RawBlock(val lines: List<String>, val hidden: Int = 0, val cut: Int = 0)

    /** Splits the raw view text into its `View Hierarchy:` blocks; the shell's notes become counts. */
    internal fun blocks(rawViews: String): List<RawBlock> {
        val out = ArrayList<RawBlock>()
        var current: MutableList<String>? = null
        var hidden = 0
        var cut = 0
        fun flush() {
            current?.let { if (it.isNotEmpty()) out += RawBlock(it, hidden, cut) }
        }
        for (line in rawViews.lines()) {
            val trimmed = line.trim()
            if (trimmed == BLOCK_MARKER) {
                flush()
                current = ArrayList()
                hidden = 0
                cut = 0
                continue
            }
            if (trimmed.startsWith(HIDDEN_NOTE.trim())) {
                hidden += trimmed.substringAfterLast(' ').toIntOrNull() ?: 0
                continue
            }
            if (trimmed.startsWith(CUT_NOTE.trim())) {
                cut += trimmed.substringAfterLast(' ').toIntOrNull() ?: 0
                continue
            }
            if (line.isBlank()) continue
            current?.add(line)
        }
        flush()
        return out
    }

    private fun indent(line: String): Int = line.length - line.trimStart(' ').length

    /**
     * Compacts one block. Depth is measured from the block's first line. A GONE view is printed but its
     * subtree is only counted; a view past [MAX_DEPTH] is only counted.
     */
    internal fun compactBlock(lines: List<String>): String = buildString {
        if (lines.isEmpty()) return@buildString
        val base = indent(lines.first())
        var skipBelowDepth = -1
        var pendingGone: Pair<Int, Node>? = null
        var goneCount = 0
        var tooDeep = 0
        fun flushGone() {
            pendingGone?.let { (_, node) -> appendLine(renderNode(node, goneCount)) }
            pendingGone = null
            goneCount = 0
        }
        for (line in lines) {
            val depth = ((indent(line) - base).coerceAtLeast(0) + 1) / 2
            if (skipBelowDepth >= 0) {
                if (depth > skipBelowDepth) {
                    goneCount++
                    continue
                }
                skipBelowDepth = -1
                flushGone()
            }
            val node = parseNode(depth, line) ?: continue
            if (depth > MAX_DEPTH) {
                tooDeep++
                continue
            }
            if (node.parsed && node.visibility == 'G') {
                pendingGone = depth to node
                skipBelowDepth = depth
                continue
            }
            appendLine(renderNode(node))
        }
        flushGone()
        if (tooDeep > 0) appendLine("(+$tooDeep view(s) deeper than $MAX_DEPTH not printed)")
    }.trimEnd()

    /**
     * The compacted view hierarchy section body. The smallest block (the status-bar window on the
     * measured ROM) is printed first, so the budget cut lands in the large shade tree, never in the bar.
     */
    fun renderViews(rawViews: String): String {
        val compacted = blocks(rawViews)
            .sortedBy { it.lines.size }
            .mapIndexed { index, block ->
                val root = parseNode(0, block.lines.first())?.className ?: "unknown"
                val notes = buildString {
                    if (block.hidden > 0) append(", ${block.hidden} hidden by the shell")
                    if (block.cut > 0) append(", ${block.cut} cut past $MAX_RAW_BLOCK_LINES")
                }
                "-- window root ${index + 1}: $root (${block.lines.size} views$notes) --\n" +
                    compactBlock(block.lines)
            }
        val body = compacted.joinToString("\n")
        // `head -c` cuts silently; a raw text at the cap says so, so a missing view is never a mystery.
        val capped = rawViews.length >= MAX_RAW_VIEW_BYTES - 1
        // The note goes first: the report budget below may cut the end of the body.
        return bound(
            if (capped && body.isNotBlank()) {
                "(raw capture reached $MAX_RAW_VIEW_BYTES bytes; the largest window was cut)\n$body"
            } else {
                body
            },
            MAX_VIEW_CHARS
        )
    }

    /** One System UI window from `dumpsys window windows`. */
    internal data class WindowInfo(
        val index: String,
        val title: String,
        val pkg: String?,
        val type: String?,
        val frame: String?,
        val viewVisibility: String?,
        val visible: String?
    )

    private val WINDOW_HEADER = Regex("""^\s*Window #(\d+) Window\{[0-9a-f]+ u\d+ (.+?)\}:?\s*$""")
    private val PACKAGE = Regex("""\bpackage=(\S+)""")
    private val TYPE = Regex("""\bty=([A-Z_0-9]+)""")
    private val FRAME = Regex("""\bframe=(\[-?\d+,-?\d+\]\[-?\d+,-?\d+\])""")
    private val VIEW_VISIBILITY = Regex("""mViewVisibility=(0x[0-9a-f]+)""")
    private val IS_VISIBLE = Regex("""^\s*isVisible=(\w+)""")

    /** Parses the grep-reduced window list; every window is returned, filtering is [renderWindows]. */
    internal fun parseWindows(rawWindows: String): List<WindowInfo> {
        val out = ArrayList<WindowInfo>()
        var current: WindowInfo? = null
        for (line in rawWindows.lines()) {
            val header = WINDOW_HEADER.find(line)
            if (header != null) {
                current?.let { out += it }
                current = WindowInfo(header.groupValues[1], header.groupValues[2], null, null, null, null, null)
                continue
            }
            val w = current ?: continue
            current = w.copy(
                pkg = w.pkg ?: PACKAGE.find(line)?.groupValues?.get(1),
                type = w.type ?: TYPE.find(line)?.groupValues?.get(1),
                frame = w.frame ?: FRAME.find(line)?.groupValues?.get(1),
                viewVisibility = w.viewVisibility ?: VIEW_VISIBILITY.find(line)?.groupValues?.get(1),
                visible = w.visible ?: IS_VISIBLE.find(line)?.groupValues?.get(1)
            )
        }
        current?.let { out += it }
        return out
    }

    /**
     * Only [systemUi]'s own windows: another app's window title (what the user has open) never reaches
     * the report.
     */
    fun renderWindows(rawWindows: String, systemUi: String = SYSTEM_UI): String {
        val all = parseWindows(rawWindows)
        val own = all.filter { it.pkg == systemUi }
        val body = buildString {
            appendLine("systemuiWindows=${own.size} of ${all.size}")
            own.forEach {
                appendLine(
                    "window #${it.index} title=${it.title} ty=${it.type ?: "unknown"} " +
                        "frame=${it.frame ?: "unknown"} viewVisibility=${it.viewVisibility ?: "unknown"} " +
                        "visible=${it.visible ?: "unknown"}"
                )
            }
        }.trimEnd()
        return bound(body, MAX_WINDOW_CHARS)
    }

    /** The raw text between [start] and the next `=== … (raw) ===` marker. */
    internal fun rawPart(output: String, start: String): String {
        val at = output.indexOf(start)
        if (at < 0) return ""
        val rest = output.substring(at + start.length)
        val end = listOf(VIEW_MARKER, WINDOWS_MARKER)
            .map { rest.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull() ?: rest.length
        return rest.substring(0, end).trim('\n', '\r')
    }

    private val DENIED = listOf(
        "permission denied",
        "permission denial",
        "can't find service",
        "not found",
        "timed out"
    )

    /**
     * The two report sections from one privileged call. [output] null means the call was not made;
     * [skipReason] then says why (no route, a background report). A failed call (`root log collection
     * failed…`, `(shizuku …)`) makes both sections unreadable with that text.
     */
    fun sections(output: String?, skipReason: String): List<CaptureSection> {
        if (output == null) {
            val why = skipReason.ifBlank { "not attempted" }
            return listOf(
                CaptureSection(VIEW_TITLE, SectionState.SKIPPED, why),
                CaptureSection(WINDOWS_TITLE, SectionState.SKIPPED, why)
            )
        }
        if (!output.contains(VIEW_MARKER) && !output.contains(WINDOWS_MARKER)) {
            val why = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?.take(300) ?: "no output"
            return listOf(
                CaptureSection(VIEW_TITLE, SectionState.UNREADABLE, why),
                CaptureSection(WINDOWS_TITLE, SectionState.UNREADABLE, why)
            )
        }
        val rawViews = rawPart(output, VIEW_MARKER)
        val rawWindows = rawPart(output, WINDOWS_MARKER)
        val views = renderViews(rawViews)
        val viewSection = when {
            views.isNotBlank() -> CaptureSection(VIEW_TITLE, SectionState.PRESENT, "", views)
            deniedLine(rawViews) != null -> CaptureSection(
                VIEW_TITLE, SectionState.UNREADABLE, deniedLine(rawViews)!!
            )
            else -> CaptureSection(
                VIEW_TITLE,
                SectionState.EMPTY,
                "System UI dumpsys printed no View Hierarchy block on this ROM"
            )
        }
        val windows = renderWindows(rawWindows)
        val windowSection = when {
            parseWindows(rawWindows).isNotEmpty() ->
                CaptureSection(WINDOWS_TITLE, SectionState.PRESENT, "", windows)
            deniedLine(rawWindows) != null -> CaptureSection(
                WINDOWS_TITLE, SectionState.UNREADABLE, deniedLine(rawWindows)!!
            )
            else -> CaptureSection(WINDOWS_TITLE, SectionState.EMPTY, "dumpsys window printed no window")
        }
        return listOf(viewSection, windowSection)
    }

    private fun deniedLine(text: String): String? = text.lineSequence()
        .map { it.trim() }
        .firstOrNull { line -> DENIED.any { line.contains(it, ignoreCase = true) } }
        ?.take(300)

    internal fun bound(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + "\n… [truncated ${text.length - max} chars]"
}
