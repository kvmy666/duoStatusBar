package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A deferred rebuild must survive the wait for a status-bar root: the plan is stored before the retry,
 * and `attach()` consumes it instead of returning early on the still-live element.
 */
class LiveRebuildConsumeTest {

    @Test
    fun `requesting a rebuild never clobbers an existing plan`() {
        assertEquals(
            LiveRebuild.ENGINE,
            LiveApply.nextPendingRebuild(LiveRebuild.ENGINE, LiveRebuild.SIZE)
        )
        assertEquals(
            LiveRebuild.DESIGN,
            LiveApply.nextPendingRebuild(LiveRebuild.NONE, LiveRebuild.DESIGN)
        )
        assertEquals(
            LiveRebuild.NONE,
            LiveApply.nextPendingRebuild(LiveRebuild.NONE, LiveRebuild.NONE)
        )
    }

    @Test
    fun `an existing element with a pending plan rebuilds instead of returning early`() {
        assertEquals(
            LiveAttachAction.REBUILD,
            LiveApply.attachAction(hasElement = true, pending = LiveRebuild.ENGINE)
        )
        assertEquals(
            LiveAttachAction.KEEP,
            LiveApply.attachAction(hasElement = true, pending = LiveRebuild.NONE)
        )
    }

    @Test
    fun `a missing element always takes the normal creation path`() {
        assertEquals(
            LiveAttachAction.CREATE,
            LiveApply.attachAction(hasElement = false, pending = LiveRebuild.ENGINE)
        )
        assertEquals(
            LiveAttachAction.CREATE,
            LiveApply.attachAction(hasElement = false, pending = LiveRebuild.NONE)
        )
    }

    @Test
    fun `an element from a previous window is replaced, never kept`() {
        // R4/A1: after a rotation the live element is still attached to its old window. `hasElement`
        // alone made attach() return KEEP and the new bar stayed stock.
        assertEquals(
            LiveAttachAction.STALE,
            LiveApply.attachAction(
                hasElement = true,
                pending = LiveRebuild.NONE,
                sameWindow = false
            )
        )
        assertEquals(
            LiveAttachAction.KEEP,
            LiveApply.attachAction(
                hasElement = true,
                pending = LiveRebuild.NONE,
                sameWindow = true
            )
        )
        // A pending settings plan still wins: its rebuild path also replaces the old window's element.
        assertEquals(
            LiveAttachAction.REBUILD,
            LiveApply.attachAction(
                hasElement = true,
                pending = LiveRebuild.ENGINE,
                sameWindow = false
            )
        )
    }
}
