package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.settings.DuoPrefs

/**
 * What a live settings change needs from the host. [DESIGN], [ENGINE] and [SIZE] all mean the same
 * mechanism: tear the live element down and attach a fresh one in-process (never a System UI restart).
 */
internal enum class LiveRebuild { NONE, DESIGN, ENGINE, SIZE }

/** The branch `attach()` takes before it would otherwise return true for a live element. */
internal enum class LiveAttachAction { CREATE, KEEP, REBUILD, STALE }

/**
 * Decides, without touching Android, whether a settings change can be applied to the live element.
 *
 * A design change always wins: the artwork is loaded once per element, so a fresh view is the only way
 * to draw the other drawing. An engine change needs the same fresh view. A size change is rebuilt live
 * only when the user asked for live apply and the change did not come from a rotation: [applySavedSize]
 * means the per-orientation size is drawn by the existing in-place geometry path, so rebuilding there
 * would tear down a working element on every rotation. No element means nothing to rebuild.
 */
internal object LiveApply {

    /**
     * BUG-4: a live stage change that resolves a different renderer must rebuild the element. Only a
     * live element can be rebuilt, and only a renderer-to-renderer switch counts: NONE is the stage-0
     * teardown path, and no element means the next attach already reads the current stage.
     */
    fun needsRendererRebuild(
        previous: DuoRenderer?,
        next: DuoRenderer?,
        hasElement: Boolean
    ): Boolean =
        hasElement && previous != null && next != null &&
            previous != DuoRenderer.NONE && next != DuoRenderer.NONE && previous != next

    /**
     * Merge a requested rebuild into the one already pending. A real plan is never clobbered by a
     * later request; this is what lets a null-root retry keep the reason it was scheduled for.
     */
    fun nextPendingRebuild(current: LiveRebuild, requested: LiveRebuild): LiveRebuild =
        if (current != LiveRebuild.NONE) current else requested

    /**
     * What `attach()` does with a live element: keep it, consume a pending rebuild, create one, or
     * replace an element left in a previous window.
     *
     * R4/A1: `element != null` is not proof that the element belongs to the window we are attaching
     * into. After a rotation or a recreated status-bar window the old view is still attached to its old
     * tree, so returning KEEP left the dump saying "attached" while the new bar stayed stock. [sameWindow]
     * is `element.isAttachedToWindow && element.rootView === window.rootView`, computed by the caller
     * (this object never touches Android). A pending settings plan still wins, because its rebuild path
     * also replaces the old window's element.
     */
    fun attachAction(
        hasElement: Boolean,
        pending: LiveRebuild,
        sameWindow: Boolean = true
    ): LiveAttachAction = when {
        !hasElement -> LiveAttachAction.CREATE
        pending != LiveRebuild.NONE -> LiveAttachAction.REBUILD
        !sameWindow -> LiveAttachAction.STALE
        else -> LiveAttachAction.KEEP
    }

    fun plan(
        previousDesign: String?,
        freshDesign: String?,
        previousEngine: String?,
        freshEngine: String?,
        previousSize: Int,
        freshSize: Int,
        liveApply: Boolean,
        hasElement: Boolean,
        applySavedSize: Boolean
    ): LiveRebuild {
        if (!hasElement) return LiveRebuild.NONE
        if (DuoPrefs.normalizeDesignStyle(previousDesign) !=
            DuoPrefs.normalizeDesignStyle(freshDesign)
        ) {
            return LiveRebuild.DESIGN
        }
        if (DuoPrefs.normalizeEngine(previousEngine) != DuoPrefs.normalizeEngine(freshEngine)) {
            return LiveRebuild.ENGINE
        }
        if (previousSize != freshSize && liveApply && !applySavedSize) return LiveRebuild.SIZE
        return LiveRebuild.NONE
    }
}
