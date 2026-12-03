package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup

/** The closed outcome of one [IosV3SurfaceLifecycle.adopt]/[IosV3SurfaceLifecycle.verify]. */
internal sealed class IosV3Adoption {
    data class Attached(val block: View, val proof: IosV3ProofData) : IosV3Adoption()
    data class Same(val block: View, val proof: IosV3ProofData) : IosV3Adoption()
    data class None(val reason: String) : IosV3Adoption()
}

/**
 * One block per surface, keyed by row identity (`.pm/out-r28/attach-points.md` §2 "One block per
 * surface", §8 a measured One UI surface; `.pm/R28-report.md` "What the v3 engine must implement"
 * and risk 3).
 *
 * General rule: the first `adopt` creates one block and inserts it after the visible battery node. While
 * the same row owns the same battery position, `adopt` returns [IosV3Adoption.Same] and rebuilds
 * nothing. If the block was detached or reordered, the existing block is re-appended and the reassert
 * count rises. A different row creates and inserts exactly one new block for the new row, and only then
 * removes the old block, so a failed create/insert never leaves the stock battery hidden with no block.
 * When the visible node becomes a Compose sibling after the classic stub (vendor One UI ordering), the
 * block is re-appended after that node with reason `visible_battery_born`, without a rebuild.
 *
 * UNVERIFIED: the hide route is the planned view/Compose route from attach-points §10 (hide execution is
 * owned by the hide lane), the tint source is the seed default (tint lane) and no family is enabled yet.
 */
internal class IosV3SurfaceLifecycle(
    private val createBlock: (IosV3Surface) -> View,
    private val onProof: (IosV3ProofData) -> Unit = {}
) {

    private class Entry(
        val row: ViewGroup,
        val block: View,
        val root: View,
        var node: IosV3BatteryNode
    ) {
        var reasserts: Int = 0
        var lastKind: IosV3BatteryKind? = null
        var proof: IosV3ProofData? = null

        /** The standard row the layout check moved the block to; a later adopt must keep it there. */
        var ancestor: ViewGroup? = null
    }

    private val entries = LinkedHashMap<IosV3Surface, Entry>()
    private val created = HashMap<IosV3Surface, Int>()
    private val reasserts = HashMap<IosV3Surface, Int>()

    @Synchronized
    fun adopt(
        surface: IosV3Surface,
        root: View,
        cachedAnchor: IosV3BatteryNode? = null
    ): IosV3Adoption {
        val existing = entries[surface]
        var hiddenFallback = false
        val node = cachedAnchor ?: when (val result = IosV3BatteryFinder.find(surface, root)) {
            is IosV3FindResult.Found -> result.node
            is IosV3FindResult.None -> {
                // Our own hide makes the anchor GONE, so the visible-only finder misses it. Fall back to
                // the anchor stored for this entry while it still belongs to this row and root.
                val anchor = existing?.let { hiddenAnchor(it) }
                    ?: return IosV3Adoption.None(result.reason)
                hiddenFallback = true
                anchor
            }
        }

        if (existing != null) {
            if (existing.row === node.row) {
                if (atBatteryPosition(existing, node)) {
                    existing.lastKind = node.kind
                    existing.node = node
                    val reason = if (hiddenFallback) "anchor_hidden" else "same"
                    val proof = buildProof(surface, existing, node, IosV3AttachRoute.ROW, reason)
                    existing.proof = proof
                    emit(proof)
                    return IosV3Adoption.Same(existing.block, proof)
                }
                return reappend(surface, existing, node)
            }
        }

        // Create and insert the new block *before* touching the old one: if create/insert fails, the
        // previous block (and the stock node it replaced) must stay intact, never a bare row with the
        // stock battery hidden and nothing drawn (C9).
        val block = runCatching { createBlock(surface) }
            .getOrElse { return IosV3Adoption.None("create_threw") }
        val inserted = IosV3Inserter.insert(node.row, node.view, block)
        if (!inserted.inserted) return IosV3Adoption.None(inserted.reason)

        // Only now that the new row owns a block: drop the old block and replace the entry.
        if (existing != null) {
            (existing.block.parent as? ViewGroup)?.removeView(existing.block)
            entries.remove(surface)
        }

        val entry = Entry(node.row, block, root, node).apply { lastKind = node.kind }
        entries[surface] = entry
        created[surface] = (created[surface] ?: 0) + 1
        val proof = buildProof(surface, entry, node, inserted.route, inserted.reason)
        entry.proof = proof
        emit(proof)
        return IosV3Adoption.Attached(block, proof)
    }

    /**
     * One layout check per call: re-finds the visible node, re-appends if the vendor reordered it, asks
     * [IosV3Inserter.verifyAfterLayout] once and publishes the refreshed proof.
     */
    @Synchronized
    fun verify(surface: IosV3Surface): IosV3Adoption {
        val entry = entries[surface] ?: return IosV3Adoption.None("not_adopted")
        // R31 fix 7 / D1: an unchanged row (same block parent/index, measured, anchor still visible) is
        // a cheap no-op. No find, no re-append, no relayout and no new proof; repeated pulls stay flat.
        if (nothingChanged(entry, entry.node)) {
            val proof = entry.proof
                ?: buildProof(surface, entry, entry.node, IosV3AttachRoute.ROW, "same")
            entry.proof = proof
            return IosV3Adoption.Same(entry.block, proof)
        }
        // R30 fix 4.2: while the row and root are still the live adopted ones, keep the stored node even
        // if it is now GONE/0x0 (our hide) and even if a new visible sibling appears. Only a detached or
        // hidden/replaced row rebind adopts a different node.
        val stored = entry.node
        val rowLive = stored.view.parent === entry.row &&
            isAttachedTo(stored.view, entry.root) &&
            IosV3BatteryFinder.effectivelyVisible(entry.row, entry.root)
        val node = if (rowLive) {
            stored
        } else {
            when (val result = IosV3BatteryFinder.find(surface, entry.root)) {
                is IosV3FindResult.Found -> result.node
                is IosV3FindResult.None -> return adopt(surface, entry.root)
            }
        }
        val hiddenFallback = node === stored && !IosV3BatteryFinder.effectivelyVisible(stored.view, entry.root)
        if (node.row !== entry.row) {
            // The row changed under us: adopt the new row so it owns exactly one block (no leak, no
            // gap). Do not remove the old block here: adopt keeps it until the new block is inserted.
            return adopt(surface, entry.root)
        }
        if (!atBatteryPosition(entry, node)) return reappend(surface, entry, node)

        entry.lastKind = node.kind
        entry.node = node
        val check = IosV3Inserter.verifyAfterLayout(entry.block, node.row, node.view)
        if (check.route == IosV3AttachRoute.ANCESTOR && check.parent != null) {
            entry.ancestor = check.parent
        }
        val reason = when {
            hiddenFallback -> "anchor_hidden"
            check.route == IosV3AttachRoute.ANCESTOR -> check.reason
            else -> "same"
        }
        val proof = buildProof(surface, entry, node, check.route, reason)
        entry.proof = proof
        emit(proof)
        return IosV3Adoption.Same(entry.block, proof)
    }

    @Synchronized
    fun release(surface: IosV3Surface) {
        val entry = entries.remove(surface) ?: return
        (entry.block.parent as? ViewGroup)?.removeView(entry.block)
    }

    @Synchronized
    fun releaseAll() {
        for (surface in entries.keys.toList()) release(surface)
    }

    fun blockForTest(surface: IosV3Surface): View? = entries[surface]?.block

    fun createdCountForTest(surface: IosV3Surface): Int = created[surface] ?: 0

    /** Production read of this surface's cumulative reasserts; the *ForTest name delegates here. */
    @Synchronized
    fun reassertCount(surface: IosV3Surface): Int = reasserts[surface] ?: 0

    fun reassertCountForTest(surface: IosV3Surface): Int = reassertCount(surface)

    private fun reappend(
        surface: IosV3Surface,
        entry: Entry,
        node: IosV3BatteryNode
    ): IosV3Adoption {
        val reason = if (node.kind == IosV3BatteryKind.COMPOSE &&
            entry.lastKind != IosV3BatteryKind.COMPOSE
        ) {
            "visible_battery_born"
        } else {
            "reasserted"
        }
        entry.node = node
        val ancestor = entry.ancestor
        if (ancestor != null && entry.block.parent === ancestor) {
            // An ancestor-placed block stays in the ancestor; never drag it back into the foreign row.
            entry.lastKind = node.kind
            val proof = buildProof(surface, entry, node, IosV3AttachRoute.ANCESTOR, reason)
            entry.proof = proof
            emit(proof)
            return IosV3Adoption.Same(entry.block, proof)
        }
        val result = IosV3Inserter.reappend(node.row, node.view, entry.block)
        entry.lastKind = node.kind
        if (result.inserted) {
            entry.reasserts += 1
            reasserts[surface] = (reasserts[surface] ?: 0) + 1
        }
        val proof = buildProof(surface, entry, node, result.route, reason)
        entry.proof = proof
        emit(proof)
        return if (result.inserted) {
            IosV3Adoption.Same(entry.block, proof)
        } else {
            IosV3Adoption.None(result.reason)
        }
    }

    /**
     * R31 fix 7 / review fix 4: the block is in its unchanged row position, measured, and the adopted
     * node object still sits in the same row/root, so a verify has nothing to do. The battery anchor
     * being INVISIBLE is *our own* hold, not a change: requiring it visible made the fast path never
     * run during a pull. A reordered block or a replaced/detached anchor still takes the normal path;
     * the hider's `reassertIfNeeded` is responsible for re-hiding a vendor-restored battery.
     */
    private fun nothingChanged(entry: Entry, node: IosV3BatteryNode): Boolean {
        val block = entry.block
        if (node !== entry.node) return false
        if (node.row !== entry.row) return false
        if (node.view.parent !== entry.row) return false
        if (!isAttachedTo(node.view, entry.root)) return false
        if (block.parent !== node.row) return false
        if (node.row.indexOfChild(block) != node.row.indexOfChild(node.view) + 1) return false
        return block.width > 0 && block.height > 0
    }

    private fun atBatteryPosition(entry: Entry, node: IosV3BatteryNode): Boolean {
        val block = entry.block
        val ancestor = entry.ancestor
        if (ancestor != null && block.parent === ancestor) return true
        if (block.parent !== node.row) return false
        return node.row.indexOfChild(block) == node.row.indexOfChild(node.view) + 1
    }

    /**
     * The entry's anchor when the visible-only finder missed it because we hid it: still parented to
     * this row and still inside the entry's root. Anything else means the anchor is gone, so the
     * caller must rebind.
     */
    private fun hiddenAnchor(entry: Entry): IosV3BatteryNode? {
        val node = entry.node
        if (node.row !== entry.row) return null
        if (node.view.parent !== entry.row) return null
        if (!isAttachedTo(node.view, entry.root)) return null
        return node
    }

    private fun isAttachedTo(view: View, root: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node === root) return true
            node = node.parent as? View
        }
        return false
    }

    private fun buildProof(
        surface: IosV3Surface,
        entry: Entry,
        node: IosV3BatteryNode,
        route: IosV3AttachRoute,
        reason: String
    ): IosV3ProofData {
        // The lifecycle cannot claim success before hide and tint have run: it publishes a pending proof
        // and the engine overrides every measured field once it has them.
        val parent = entry.block.parent as? ViewGroup
        return IosV3ProofData(
            surface = surface,
            rowClass = IosV3NodeNames.typeName(node.row),
            header = IosV3Identity.of(entry.root),
            container = IosV3Identity.containerOf(node, entry.root),
            batteryClass = IosV3NodeNames.typeName(node.view),
            batteryId = node.idName,
            index = parent?.indexOfChild(entry.block) ?: -1,
            attachRoute = route.name.lowercase(),
            attachReason = reason,
            hideRoutes = emptyMap(),
            hideReasons = emptyMap(),
            hideFailures = listOf("hide_not_run"),
            tintSource = "pending",
            capsuleFollow = "pending",
            reasserts = entry.reasserts,
            verdict = "pending"
        )
    }

    private fun emit(proof: IosV3ProofData) {
        runCatching { onProof(proof) }
    }
}

/** One row layout observation, emitted by [IosV3RowWatcher]. */
internal data class IosV3Follow(
    val widthDelta: Int,
    val scaleX: Float,
    val scaleY: Float,
    val alpha: Float,
    val reason: String
)

/**
 * Listens to the row (and the block) with an `OnLayoutChangeListener` only: no polling, no frame loop,
 * no `postDelayed` (attach-points §10 "RowChangeListener"). When the block's parent is not the row, the
 * row scale and effective alpha are copied to it and a follow observation is emitted
 * (`ancestor_scale`). When the block is a row child it inherits alpha/scale, so that observation is
 * skipped entirely (R30 perf addendum 2; the engine has no consumer for it).
 */
internal class IosV3RowWatcher(
    private val surface: IosV3Surface,
    private val onFollow: (IosV3Follow) -> Unit
) {

    private var row: ViewGroup? = null
    private var block: View? = null

    private val listener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        val currentRow = row ?: return@OnLayoutChangeListener
        val currentBlock = block ?: return@OnLayoutChangeListener
        // The normal case: the block is a row child, so it inherits the row's alpha/scale and there is no
        // consumer for an inside observation. Skip the ancestor walk, the scale Pair and the IosV3Follow
        // allocation entirely (R30 perf addendum 2); only an outside/ancestor block needs them.
        if (currentBlock.parent === currentRow) return@OnLayoutChangeListener
        val delta = IosV3FollowModel.widthDelta(oldRight - oldLeft, right - left)
        val (scaleX, scaleY) = IosV3FollowModel.copyScaleIfOutside(currentRow, currentBlock)
        val alpha = IosV3FollowModel.effectiveAlpha(currentRow)
        currentBlock.alpha = alpha
        onFollow(IosV3Follow(delta, scaleX, scaleY, alpha, "ancestor_scale"))
    }

    fun attach(row: ViewGroup, block: View) {
        detach()
        this.row = row
        this.block = block
        row.addOnLayoutChangeListener(listener)
        block.addOnLayoutChangeListener(listener)
    }

    fun detach() {
        row?.removeOnLayoutChangeListener(listener)
        block?.removeOnLayoutChangeListener(listener)
        row = null
        block = null
    }
}

/** Pure follow arithmetic so the watcher has no vendor constants. */
internal object IosV3FollowModel {

    /** `new - old`, in px. */
    fun widthDelta(old: Int, new: Int): Int = new - old

    /** Product of the view's and its visible ancestors' alpha, clamped to `[0,1]`. */
    fun effectiveAlpha(row: View): Float {
        var alpha = 1f
        var node: View? = row
        while (node != null) {
            val value = node.alpha
            if (value.isFinite()) alpha *= value.coerceIn(0f, 1f)
            node = node.parent as? View
        }
        return alpha.coerceIn(0f, 1f)
    }

    /**
     * Copies the row scale to the block only when the block has left the row (ancestor placement); a
     * block inside the row inherits the scale, so its own value is left untouched. Returns the applied
     * pair.
     */
    fun copyScaleIfOutside(row: View, block: View): Pair<Float, Float> {
        if (block.parent !== row) {
            block.scaleX = row.scaleX
            block.scaleY = row.scaleY
        }
        return block.scaleX to block.scaleY
    }
}
