package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import java.util.IdentityHashMap

/**
 * R29: the v3 engine owns the block *and* its structural hiding, so the legacy V2 structural hide must
 * not run while v3 is active. Its stale INVISIBLE host would make the v3 visible-only finder refuse the
 * shade battery (`no_battery_node`). Pure decision so it can be tested without a view or the real hider;
 * the caller restores [IosStructuralBattery] instead when this returns false.
 */
internal fun iosStructuralHideApplies(iosV3Active: Boolean): Boolean = !iosV3Active

/**
 * Hides the stock battery on the keyguard/shade bars when it is drawn by a structural Compose host.
 *
 * Report 20261130-010945 measured iOS mode with `owner=ios stage=0`: the keyguard bar had a GONE/0x0
 * `BatteryMeterView` plus a visible `ComposeView 64x36`, and the shade had
 * `battery_meter_composable_view`; the A17 emulator has the same Compose sibling in `system_icons`.
 * Lane 1 hid the Duo-side structural battery, but iOS had no equivalent, so the stock battery stayed
 * on screen over the iOS glyph.
 *
 * This owner is deliberately narrow: it only touches a `*ComposeView` host, because the ImageView leaf
 * belongs to [IosBatteryV2] and hiding its ancestor would hide the iOS glyph. The host is hidden with
 * its layout kept ([StockIconHider.hideKeepLayout]) and restored exactly on teardown.
 */
internal object IosStructuralBattery {

    /** The `ios v2` diagnostics site; [IosV2Log.branchOnce] prepends `ios v2 battery: `. */
    private const val SITE = "battery"

    /** One hider, so [restore] can put back every host this owner hid. */
    private val hider = StockIconHider()

    /** The hosts already hidden, by identity: a repeated layout pass must not re-hide or re-log. */
    private val hidden = IdentityHashMap<View, Boolean>()

    /**
     * Resolves the bar structurally from [root] and hides its Compose battery host, if there is one.
     *
     * [root] may be a shade window root, a shade header, or a keyguard strip. A failure leaves the
     * stock bar untouched; nothing here guesses an id, class or vendor name.
     */
    fun apply(root: View?, context: Context, rom: RomAdapter) {
        if (root == null) return
        try {
            // Drop bookkeeping for hosts torn out of the window, so a long-lived SystemUI does not hold
            // dead views across a re-inflation. A detached host is no longer this owner's concern.
            hidden.keys.removeAll { !it.isAttachedToWindow }
            val finder = ContainerFinder(context, rom, LogOnce())
            val strip = resolveStrip(finder, root) ?: return
            val host = finder.findBatteryHost(strip)
            if (host == null) {
                IosV2Log.branchOnce(SITE, "host none")
                return
            }
            // Only the structural Compose host is ours. An ImageView host is IosBatteryV2's leaf; a
            // host containing one would hide the iOS glyph with its ancestor.
            if (!host.javaClass.name.endsWith("ComposeView")) return
            if (containsImageView(host)) return
            if (hidden.containsKey(host)) return
            hider.hideKeepLayout(host)
            hidden[host] = true
            IosV2Log.branchOnce(
                SITE,
                "structural host hidden ${host.javaClass.simpleName} ${host.width}x${host.height}"
            )
        } catch (t: Throwable) {
            IosV2Log.failureOnce(SITE, t)
        }
    }

    /** Puts every host this owner hid back as it was (teardown / iOS off). Guarded, never throws. */
    fun restore() {
        try {
            hider.restore()
        } catch (t: Throwable) {
            IosV2Log.failureOnce("$SITE.restore", t)
        } finally {
            hidden.clear()
        }
    }

    /**
     * The bar/header container to resolve the battery from. A bar or header handed in directly is
     * mapped to its bar; a shade window root has no bar ancestor, so it is used as the container and
     * [ContainerFinder.findBatteryHost]'s exactly-one rule keeps an ambiguous window untouched.
     */
    private fun resolveStrip(finder: ContainerFinder, root: View): ViewGroup? {
        val bar = finder.findBar(root)
        if (bar is ViewGroup) return bar
        return root as? ViewGroup
    }

    /** True when [view] is an ImageView or holds one anywhere below it. */
    private fun containsImageView(view: View): Boolean {
        if (view is ImageView) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsImageView(view.getChildAt(i))) return true
            }
        }
        return false
    }
}
