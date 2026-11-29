package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-4: a live stage change must rebuild the element when the renderer changes, but not on the off
 * path (stage 0 already tears down) and not on a same-renderer refresh.
 */
class LiveApplyRendererTest {

    @Test
    fun `Rive to Canvas needs a rebuild`() {
        assertTrue(LiveApply.needsRendererRebuild(DuoRenderer.RIVE, DuoRenderer.CANVAS, true))
    }

    @Test
    fun `Canvas to Rive needs a rebuild`() {
        assertTrue(LiveApply.needsRendererRebuild(DuoRenderer.CANVAS, DuoRenderer.RIVE, true))
    }

    @Test
    fun `the same renderer never rebuilds`() {
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.RIVE, DuoRenderer.RIVE, true))
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.CANVAS, DuoRenderer.CANVAS, true))
    }

    @Test
    fun `clearing to NONE is handled by the stage-0 teardown path`() {
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.RIVE, DuoRenderer.NONE, true))
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.CANVAS, DuoRenderer.NONE, true))
    }

    @Test
    fun `coming back from NONE is not a renderer-to-renderer rebuild`() {
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.NONE, DuoRenderer.RIVE, true))
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.NONE, DuoRenderer.CANVAS, true))
    }

    @Test
    fun `no element means nothing to rebuild`() {
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.RIVE, DuoRenderer.CANVAS, false))
    }

    @Test
    fun `missing renderers are never a rebuild`() {
        assertFalse(LiveApply.needsRendererRebuild(null, DuoRenderer.CANVAS, true))
        assertFalse(LiveApply.needsRendererRebuild(DuoRenderer.RIVE, null, true))
    }
}
