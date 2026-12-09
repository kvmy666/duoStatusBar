package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ITEM 3: the `screen:` shade token must come from the measured panel-expansion fact.
 *
 * Field reports u1210b/u1210c print `keyguard=shown shade=open` while the panel is collapsed: on the
 * keyguard the shade window root is attached/shown even when the panel is not expanded, so
 * `root.isShown` is not expansion proof. The tuples below are the measured facts:
 * keyguard state, shade-root `isShown`, and the independent expansion fact (null = unmeasured).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenStateTruthTest {

    private fun state(
        keyguard: Boolean?,
        rootShown: Boolean?,
        expanded: Boolean?
    ) = ScreenState(
        interactive = true,
        keyguardLocked = keyguard,
        shadeShown = rootShown,
        qsShown = null,
        displayOn = true,
        shadeExpanded = expanded
    )

    private fun shadeToken(state: ScreenState): String =
        Regex("""\bshade=(\w+)""").find(SurfaceFacts.screenLine(state))?.groupValues?.get(1)
            ?: error("no shade token in ${SurfaceFacts.screenLine(state)}")

    @Test
    fun `keyguard root shown with no expansion fact is unknown`() {
        // Base printed `open` here: the root fact is not expansion proof on the keyguard.
        assertEquals("unknown", shadeToken(state(keyguard = true, rootShown = true, expanded = null)))
    }

    @Test
    fun `a measured expansion true is open`() {
        assertEquals("open", shadeToken(state(keyguard = true, rootShown = false, expanded = true)))
    }

    @Test
    fun `a measured expansion false is closed`() {
        assertEquals("closed", shadeToken(state(keyguard = false, rootShown = true, expanded = false)))
    }

    @Test
    fun `keyguard hidden with no expansion fact keeps the root behaviour`() {
        assertEquals("open", shadeToken(state(keyguard = false, rootShown = true, expanded = null)))
        assertEquals("closed", shadeToken(state(keyguard = false, rootShown = false, expanded = null)))
    }

    @Test
    fun `an unmeasured keyguard with an unmeasured root stays unknown`() {
        assertEquals("unknown", shadeToken(state(keyguard = null, rootShown = null, expanded = null)))
    }

    @Test
    fun `the shade token is deterministic over 100 replays`() {
        val tuples = listOf(
            Triple(true, true, null) to "unknown",
            Triple(true, false, true) to "open",
            Triple(false, true, false) to "closed",
            Triple(false, true, null) to "open",
            Triple(null, null, null) to "unknown"
        )
        repeat(100) {
            for ((tuple, expected) in tuples) {
                val (keyguard, rootShown, expanded) = tuple
                assertEquals(expected, shadeToken(state(keyguard, rootShown, expanded)))
            }
        }
    }
}
