package io.github.kvmy666.duostatusbar.hook

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.hook.diag.HostFacts
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import java.util.Locale

/**
 * R37 B2: the `duo hide proof` seam.
 *
 * A requested stock slot (mobile/wifi) that is still visible after a hide is the one fact that turns a
 * "hide applied" line into a false claim. This walks a bounded slice of the row and names the still
 * visible leaf with only a class/id token, its size, its flags and its alpha - never its text, tag,
 * content description or package path. It is called after a hide/layout pass (never per frame), adds
 * no listener and returns null when nothing leaked, so a healthy surface writes no line at all.
 */
internal object DuoHideProof {

    const val MAX_LINE = 240
    const val MAX_LEAVES = 4
    const val MAX_VIEWS = 128
    const val MAX_DEPTH = 8

    /** The bounded facts a leaked leaf contributes to the line. Pure, so it is JVM-testable. */
    data class LeafFact(
        val token: String,
        val width: Int,
        val height: Int,
        val visibility: Int,
        val shown: Boolean,
        val globalVisible: Boolean,
        val alpha: Float
    )

    /**
     * The exact report line. [leaves] is capped at [MAX_LEAVES] and the whole line at [MAX_LINE];
     * when a leaf does not fit, `state` becomes `trunc` rather than cutting a token in half.
     */
    fun line(
        surface: String,
        slots: List<String>,
        widthBefore: Int,
        widthAfter: Int,
        containerToken: String,
        containerWidth: Int,
        containerHeight: Int,
        containerVisibility: Int,
        leaves: List<LeafFact>,
        state: String
    ): String {
        val sb = StringBuilder(160)
        sb.append("duo hide proof: surface=").append(surface)
        sb.append(" slots=").append(slots.joinToString(","))
        sb.append(" widthBefore=").append(widthBefore)
        sb.append(" widthAfter=").append(widthAfter)
        sb.append(" container=").append(containerToken)
        sb.append(" size=").append(containerWidth).append('x').append(containerHeight)
        sb.append(" vis=").append(containerVisibility)
        sb.append(" leaves=")
        var stateOut = state
        var appended = 0
        for (leaf in leaves) {
            if (appended >= MAX_LEAVES) {
                stateOut = "trunc"
                break
            }
            val fact = leafFact(leaf)
            val candidate = if (appended == 0) fact else ";$fact"
            // Reserve room for " state=<leak|trunc>" (12) so the final line is never cut.
            if (sb.length + candidate.length + 12 > MAX_LINE) {
                stateOut = "trunc"
                break
            }
            sb.append(candidate)
            appended++
        }
        sb.append(" state=").append(stateOut)
        val out = sb.toString()
        return if (out.length <= MAX_LINE) out else out.take(MAX_LINE)
    }

    /**
     * Read-only probe. Returns one line only when a requested-slot leaf is still visible, measured,
     * `isShown` and globally visible after the hide; null otherwise. Bounded to [MAX_VIEWS] views and
     * [MAX_DEPTH] levels, so a broken/cyclic tree cannot spin the caller.
     */
    fun probeNow(
        surface: String,
        slots: Collection<String>,
        widthBefore: Int,
        widthAfter: Int,
        container: View?,
        root: View?,
        globalVisibleOf: (View) -> Boolean = { view ->
            runCatching { view.getGlobalVisibleRect(Rect()) }.getOrDefault(false)
        },
        isShownOf: (View) -> Boolean = { view -> runCatching { view.isShown }.getOrDefault(false) }
    ): String? {
        if (root == null) return null
        val wanted = slots.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return null
        val leaves = ArrayList<LeafFact>(MAX_LEAVES)
        var matched = 0
        var truncated = false
        val pending = ArrayDeque<Pair<View, Int>>()
        pending.addLast(root to 0)
        var visited = 0
        while (pending.isNotEmpty()) {
            if (visited >= MAX_VIEWS) {
                truncated = true
                break
            }
            val (view, depth) = pending.removeLast()
            visited++
            val slot = slotOf(view)
            if (slot != null && slot in wanted) {
                val shown = isShownOf(view)
                val globalVisible = globalVisibleOf(view)
                if (view.visibility == View.VISIBLE && view.width > 0 && view.height > 0 &&
                    shown && globalVisible
                ) {
                    matched++
                    if (leaves.size < MAX_LEAVES) {
                        leaves += LeafFact(
                            token = HostFacts.viewToken(view),
                            width = view.width,
                            height = view.height,
                            visibility = view.visibility,
                            shown = shown,
                            globalVisible = globalVisible,
                            alpha = view.alpha
                        )
                    } else {
                        truncated = true
                    }
                }
            }
            if (depth >= MAX_DEPTH) continue
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    val child = view.getChildAt(index) ?: continue
                    pending.addLast(child to depth + 1)
                }
            }
        }
        if (matched == 0 || leaves.isEmpty()) return null
        return line(
            surface = surface,
            slots = wanted.toList(),
            widthBefore = widthBefore,
            widthAfter = widthAfter,
            containerToken = HostFacts.viewToken(container),
            containerWidth = container?.width ?: 0,
            containerHeight = container?.height ?: 0,
            containerVisibility = container?.visibility ?: 0,
            leaves = leaves,
            state = if (truncated) "trunc" else "leak"
        )
    }

    private fun leafFact(leaf: LeafFact): String =
        leaf.token + ":" + leaf.width + "x" + leaf.height +
            ":vis=" + leaf.visibility +
            ":shown=" + leaf.shown +
            ":gv=" + leaf.globalVisible +
            ":alpha=" + String.format(Locale.US, "%.2f", leaf.alpha)

    /** The container's own slot key, else the resource entry name; never the tag or text. */
    private fun slotOf(view: View): String? {
        IosV3IgnoredSlots.readSlot(view)?.let { return it }
        val id = view.id
        if (id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(id).trim().lowercase().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }
}
