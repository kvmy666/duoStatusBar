package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4: the drawing card must report the module's real renderer, not the stored engine setting. These
 * cases pin the parsing and the exact wording, including the reason precedence and the no-reason path.
 */
class EngineTruthTest {

    private val status = "process=com.android.systemui pid=10747 · owner=duo · stage=2 · renderer=Canvas " +
        "· attached=true · size=135% · offset=0dp · split=false · lock=false · icons=0dp · edge=100% " +
        "· percent=true · rev=18087 · riveAttempts=0 · rendererReason=p2_no_rive · hookCode=151"

    private fun display(truth: EngineTruth): String = truth.display(
        usingFormat = "Using %1\$s",
        riveLabel = "Animated",
        canvasLabel = "Compatible",
        autoLabel = "Automatic",
        canvasFormat = "Animated is drawing with Canvas: %1\$s",
        canvasNoReason = "Animated is drawing with Canvas.",
        waiting = "Animated is waiting for the module"
    )

    @Test
    fun `matched Rive keeps the existing wording`() {
        val riveStatus = "process=com.android.systemui pid=10747 · owner=duo · stage=2 · renderer=Rive " +
            "· attached=true · riveAttempts=0 · hookCode=151"
        val truth = EngineTruth.parse(DuoPrefs.ENGINE_RIVE, riveStatus)
        assertEquals("Rive", truth.renderer)
        assertNull(truth.reason)
        assertFalse(truth.mismatch)
        assertFalse(truth.waitingForModule)
        assertEquals("Using Animated", display(truth))
    }

    @Test
    fun `a Rive setting drawing Canvas reports the renderer and its reason`() {
        val truth = EngineTruth.parse(DuoPrefs.ENGINE_RIVE, status)
        assertEquals("Canvas", truth.renderer)
        assertEquals("p2_no_rive", truth.reason)
        assertTrue(truth.mismatch)
        assertEquals("Animated is drawing with Canvas: p2_no_rive", display(truth))
    }

    @Test
    fun `a missing renderer reason falls back to the Rive bind reason`() {
        val legacy = "process=com.android.systemui pid=10747 · owner=duo · stage=2 · renderer=Canvas " +
            "· attached=true · riveAttempts=1 · riveBind=box · hookCode=151"
        val truth = EngineTruth.parse(DuoPrefs.ENGINE_RIVE, legacy)
        assertEquals("Canvas", truth.renderer)
        assertEquals("box", truth.reason)
        assertTrue(truth.mismatch)
        assertEquals("Animated is drawing with Canvas: box", display(truth))
    }

    @Test
    fun `renderer none is waiting, not a Rive claim`() {
        val truth = EngineTruth.parse(
            DuoPrefs.ENGINE_RIVE,
            "process=com.android.systemui pid=10747 · owner=duo · stage=0 · renderer=none · attached=false"
        )
        assertEquals("none", truth.renderer)
        assertTrue(truth.waitingForModule)
        assertFalse(truth.mismatch)
        assertEquals("Animated is waiting for the module", display(truth))
    }

    @Test
    fun `an absent status is waiting too, never Using Animated`() {
        val truth = EngineTruth.parse(DuoPrefs.ENGINE_RIVE, "")
        assertNull(truth.renderer)
        assertTrue(truth.waitingForModule)
        assertEquals("Animated is waiting for the module", display(truth))
    }

    @Test
    fun `Canvas without any reason is stated without inventing one`() {
        val truth = EngineTruth.parse(
            DuoPrefs.ENGINE_RIVE,
            "process=com.android.systemui pid=10747 · owner=duo · stage=2 · renderer=Canvas · attached=true"
        )
        assertEquals("Canvas", truth.renderer)
        assertNull(truth.reason)
        assertTrue(truth.mismatch)
        assertEquals("Animated is drawing with Canvas.", display(truth))
    }

    @Test
    fun `Compatible keeps its own wording even while Canvas draws`() {
        val truth = EngineTruth.parse(DuoPrefs.ENGINE_CANVAS, status)
        assertFalse("only the Rive setting is a mismatch", truth.mismatch)
        assertEquals("Using Compatible", display(truth))
    }

    @Test
    fun `Automatic is not treated as a Rive claim`() {
        val truth = EngineTruth.parse(DuoPrefs.ENGINE_AUTO, status)
        assertFalse(truth.mismatch)
        assertEquals("Using Automatic", display(truth))
    }
}
