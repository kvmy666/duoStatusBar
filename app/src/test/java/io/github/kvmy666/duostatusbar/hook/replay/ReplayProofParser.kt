package io.github.kvmy666.duostatusbar.hook.replay

import io.github.kvmy666.duostatusbar.hook.BOX_GONE
import io.github.kvmy666.duostatusbar.hook.BOX_INVISIBLE
import io.github.kvmy666.duostatusbar.hook.BOX_VISIBLE
import io.github.kvmy666.duostatusbar.hook.BoxFacts
import io.github.kvmy666.duostatusbar.hook.BoxNode
import io.github.kvmy666.duostatusbar.hook.BoxProof
import io.github.kvmy666.duostatusbar.hook.BoxProofResult
import io.github.kvmy666.duostatusbar.hook.Bounds
import io.github.kvmy666.duostatusbar.hook.Culprit

/** One `visibility proof failed ...` line plus the self -> root chain printed under it. */
internal data class ReplayProof(
    val surface: String,
    val reason: String,
    val rect: Bounds,
    val windowWidth: Int,
    val windowHeight: Int,
    val visible: Bounds,
    val culprit: Culprit?,
    val chain: List<BoxNode>,
    /** Chain text without the dump's four-space indent; [BoxProof.nodeLine] reproduces each line. */
    val chainLines: List<String>
)

/** The `window:` header and every proof block found in a stripped diagnostics dump. */
internal data class ReplayDump(
    val attached: Boolean,
    val attachedWidth: Int,
    val attachedHeight: Int,
    val proofs: List<ReplayProof>
)

/** One line of the reference `view tree` excerpt. */
internal data class ReplayTreeNode(
    val indent: Int,
    val className: String,
    val idName: String,
    val width: Int,
    val height: Int,
    val visibility: Int,
    val x: Int,
    val y: Int
)

/**
 * Rebuilds [BoxFacts] from a report's diagnostic text, mirroring [BoxProofCollector] without Android.
 *
 * The parser is deliberately strict: a diagnostic dump is a report artifact, so a line it cannot
 * account for is a malformed fixture (or a changed dump format), never silently skipped. Comments
 * (`# source:`, `# expect:`), the `window:` header and blank lines are the only non-dump lines.
 */
internal object ReplayProofParser {

    fun parseDump(text: String, source: String): ReplayDump {
        var attached = false
        var attachedWidth = 0
        var attachedHeight = 0
        val proofs = mutableListOf<ReplayProof>()
        var current: ProofBuilder? = null

        text.lineSequence().forEachIndexed { index, raw ->
            val lineNumber = index + 1
            val line = raw.trimEnd()
            if (line.isEmpty() || line.startsWith("#") || line == "window:") return@forEachIndexed

            val window = WINDOW_ATTACHED.matchEntire(line)
            if (window != null) {
                attached = window.groupValues[1].toBooleanStrict()
                attachedWidth = window.groupValues[2].toInt()
                attachedHeight = window.groupValues[3].toInt()
                return@forEachIndexed
            }

            val proof = PROOF.matchEntire(line)
            if (proof != null) {
                current?.let { proofs += it.build() }
                val culprit = proof.groupValues[13].takeUnless { it == "none" }?.let {
                    Culprit(
                        className = proof.groupValues[14],
                        idName = proof.groupValues[15],
                        left = proof.groupValues[16].toInt(),
                        translationX = proof.groupValues[17].toFloat(),
                        clipChildren = proof.groupValues[18].toBooleanStrict()
                    )
                }
                current = ProofBuilder(
                    surface = proof.groupValues[1],
                    reason = proof.groupValues[2],
                    rect = Bounds(
                        proof.groupValues[3].toInt(),
                        proof.groupValues[4].toInt(),
                        proof.groupValues[5].toInt(),
                        proof.groupValues[6].toInt()
                    ),
                    windowWidth = proof.groupValues[7].toInt(),
                    windowHeight = proof.groupValues[8].toInt(),
                    visible = Bounds(
                        proof.groupValues[9].toInt(),
                        proof.groupValues[10].toInt(),
                        proof.groupValues[11].toInt(),
                        proof.groupValues[12].toInt()
                    ),
                    culprit = culprit
                )
                return@forEachIndexed
            }

            val chain = CHAIN.matchEntire(line)
            if (chain != null) {
                val builder = current ?: throw malformed(source, lineNumber, line, "chain before proof")
                builder.add(chain, line)
                return@forEachIndexed
            }

            // A corpus fixture also carries the status-bar tree that [parseTree] consumes; it is a
            // known section, so its node lines are not malformed here.
            if (TREE.matchEntire(line) != null) return@forEachIndexed

            throw malformed(source, lineNumber, line, "unrecognised line")
        }
        current?.let { proofs += it.build() }
        return ReplayDump(attached, attachedWidth, attachedHeight, proofs)
    }

    fun parseTree(text: String, source: String): List<ReplayTreeNode> {
        val nodes = mutableListOf<ReplayTreeNode>()
        text.lineSequence().forEachIndexed { index, raw ->
            val lineNumber = index + 1
            val line = raw.trimEnd()
            if (line.isEmpty() || line.startsWith("#") || line == "window:") return@forEachIndexed
            if (WINDOW_ATTACHED.matchEntire(line) != null) return@forEachIndexed
            // Proof blocks share the fixture with the tree; they are not tree nodes.
            if (PROOF.matchEntire(line) != null || CHAIN.matchEntire(line) != null) return@forEachIndexed

            val match = TREE.matchEntire(line)
                ?: throw malformed(source, lineNumber, line, "unrecognised tree line")
            nodes += ReplayTreeNode(
                indent = match.groupValues[1].length,
                className = match.groupValues[2],
                idName = match.groupValues[3],
                width = match.groupValues[4].toInt(),
                height = match.groupValues[5].toInt(),
                visibility = match.groupValues[6].toInt(),
                x = match.groupValues[7].toInt(),
                y = match.groupValues[8].toInt()
            )
        }
        return nodes
    }

    private fun malformed(source: String, line: Int, text: String, why: String) =
        IllegalArgumentException("$source:$line: $why: $text")

    /** LayoutParams width/height token: `match`, `wrap`, or an integer (including `0xmatch`'s `0`). */
    private fun lp(token: String): Int = when (token) {
        "match" -> -1
        "wrap" -> -2
        else -> token.toIntOrNull()
            ?: throw IllegalArgumentException("unknown LayoutParams token: $token")
    }

    private class ProofBuilder(
        private val surface: String,
        private val reason: String,
        private val rect: Bounds,
        private val windowWidth: Int,
        private val windowHeight: Int,
        private val visible: Bounds,
        private val culprit: Culprit?
    ) {
        private val chain = mutableListOf<BoxNode>()
        private val lines = mutableListOf<String>()

        fun add(match: MatchResult, line: String) {
            val self = chain.isEmpty()
            chain += BoxNode(
                className = match.groupValues[1],
                idName = match.groupValues[2],
                // The chain line carries bounds and translationX but not getLeft(); the proof's
                // culprit line records getLeft() for the failed view, which is the chain's self.
                left = if (self) culprit?.left ?: 0 else 0,
                translationX = match.groupValues[9].toFloat(),
                clipChildren = match.groupValues[10].toBooleanStrict(),
                visibility = match.groupValues[7].toInt(),
                alpha = match.groupValues[8].toFloat(),
                bounds = Bounds(
                    match.groupValues[3].toInt(),
                    match.groupValues[4].toInt(),
                    match.groupValues[5].toInt(),
                    match.groupValues[6].toInt()
                ),
                measuredWidth = match.groupValues[11].toInt(),
                measuredHeight = match.groupValues[12].toInt(),
                lpWidth = lp(match.groupValues[13]),
                lpHeight = lp(match.groupValues[14]),
                weight = match.groupValues[15].toFloat(),
                clipToPadding = match.groupValues[16].toBooleanStrict(),
                paddingLeft = match.groupValues[17].toInt(),
                paddingTop = match.groupValues[18].toInt(),
                paddingRight = match.groupValues[19].toInt(),
                paddingBottom = match.groupValues[20].toInt(),
                contentBounds = Bounds(
                    match.groupValues[21].toInt(),
                    match.groupValues[22].toInt(),
                    match.groupValues[23].toInt(),
                    match.groupValues[24].toInt()
                )
            )
            lines += line.removePrefix("    ")
        }

        fun build(): ReplayProof = ReplayProof(
            surface = surface,
            reason = reason,
            rect = rect,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            visible = visible,
            culprit = culprit,
            chain = chain.toList(),
            chainLines = lines.toList()
        )
    }

    private val WINDOW_ATTACHED = Regex("""  attached=(true|false) size=(\d+)x(\d+)""")

    private val PROOF = Regex(
        """  visibility proof failed surface=(.*?) reason=(\S+) """ +
            """rect=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] window=(\d+)x(\d+) """ +
            """visible=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] """ +
            """culprit=(none|(\S+)#(\S+) \(left=(-?\d+), translationX=(-?[\d.]+), clip=(true|false)\))"""
    )

    private val CHAIN = Regex(
        """    (\S+)#(\S+) bounds=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] """ +
            """vis=(\d+) alpha=(-?[\d.]+) translationX=(-?[\d.]+) clip=(true|false) """ +
            """measured=(\d+)x(\d+) lp=(\S+)x(\S+) weight=(-?[\d.]+) clipToPadding=(true|false) """ +
            """padding=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] """ +
            """content=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\]"""
    )

    private val TREE = Regex(
        """( +)(\S+) id=(\S+) (\d+)x(\d+) vis=([048]) @(-?\d+),(-?\d+)"""
    )
}

/**
 * Rebuilds the [BoxFacts] and re-runs [BoxProof.evaluate] for one parsed proof, the same way
 * [BoxProofCollector] does on device. `parentOk` is assumed because a report only proves the
 * element once it is attached to the expected host.
 */
internal fun ReplayDump.resultFor(proof: ReplayProof): BoxProofResult {
    val self = proof.chain.first()
    val ancestors = proof.chain.drop(1)
    val viewRect = self.bounds
    val drawnRect = BoxProof.drawnContent(viewRect)
    val windowRect = Bounds(0, 0, proof.windowWidth, proof.windowHeight)
    val windowSized = proof.windowWidth > 0 && proof.windowHeight > 0 &&
        proof.windowWidth >= drawnRect.width && proof.windowHeight >= drawnRect.height
    val facts = BoxFacts(
        attached = attached,
        parentOk = true,
        selfVisible = self.visibility == BOX_VISIBLE,
        ancestorVisible = ancestors.all { it.visibility == BOX_VISIBLE },
        ancestorInvisible = ancestors.any { it.visibility == BOX_INVISIBLE },
        ancestorGone = ancestors.any { it.visibility == BOX_GONE },
        alpha = proof.chain.minOf { it.alpha },
        width = viewRect.width,
        height = viewRect.height,
        windowVisible = proof.chain.last().visibility == BOX_VISIBLE,
        windowSized = windowSized,
        viewRect = viewRect,
        windowRect = windowRect,
        globalVisibleRect = proof.visible,
        clipped = BoxProof.clipCulprit(proof.chain, drawnRect) != null,
        drawnRect = drawnRect
    )
    val failure = BoxProof.evaluate(facts)
    return BoxProofResult(
        surface = proof.surface,
        failure = failure,
        facts = facts,
        viewRect = viewRect,
        windowWidth = proof.windowWidth,
        windowHeight = proof.windowHeight,
        culprit = BoxProof.firstCulprit(failure, proof.chain, drawnRect),
        chain = proof.chain
    )
}
