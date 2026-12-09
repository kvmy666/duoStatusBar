package io.github.kvmy666.duostatusbar.hook.diag

/**
 * ITEM 3: the independent panel-expansion fact for the `screen:` line.
 *
 * On the keyguard the shade window root is attached/shown even while the panel is collapsed, so
 * `root.isShown` is not expansion proof there (u1210b/u1210c: `keyguard=shown shade=open`). The shared
 * panel/coverage callbacks already measure the real aggregate boolean; this holder keeps that one fact
 * process-wide so the diagnostic line can print it instead of inferring expansion from the root.
 *
 * `null` is *unmeasured*: no panel edge has been seen since the hook was installed (or the hook was
 * torn down). The line must never turn an unmeasured fact into `open`/`closed`.
 */
internal object ScreenFacts {

    @Volatile
    var shadeExpanded: Boolean? = null
        private set

    /** Records the measured aggregate panel state. Either callback may call it; the last edge wins. */
    fun note(expanded: Boolean) {
        shadeExpanded = expanded
    }

    /** Forgets the fact on teardown, so a stopped hook cannot leave a stale expansion behind. */
    fun reset() {
        shadeExpanded = null
    }
}
