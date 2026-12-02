package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import java.util.Collections
import java.util.WeakHashMap

/**
 * R30 fix 2: hold an adopted battery at 0x0 instead of `View.GONE`.
 *
 * The battery sits outside the icon container on every UI, and the keyguard battery re-appeared
 * (`.pm/brainstorms/2026-12-01-ios-v3-block.md` Q2/Q8; `.pm/R30.md` fix 2). Its controllers keep
 * updating a live view, and `IosV3SizeSource` already reads the stock box before the hide pass (fix 3),
 * so the view must stay attached and VISIBLE but measure nothing: a VISIBLE 0x0 view draws nothing and
 * reserves no width.
 *
 * Only exact instances are held (identity set), never a class of views. The original layout params and
 * visibility are restored on release. A later vendor layout/visibility restore is re-zeroed once by an
 * `OnLayoutChangeListener`; the guard prevents a re-entrant loop.
 */
internal class IosV3BatteryHold {

    private class Entry(
        val width: Int,
        val height: Int,
        val visibility: Int,
        val listener: View.OnLayoutChangeListener,
        var rezeroed: Boolean = false
    )

    private val held: MutableMap<View, Entry> =
        Collections.synchronizedMap(WeakHashMap<View, Entry>())

    /** Records the stock size/visibility, then makes this exact view measure 0x0. */
    fun hold(view: View) {
        if (synchronized(held) { held.containsKey(view) }) return
        val params = view.layoutParams ?: return
        val entry = Entry(
            width = params.width,
            height = params.height,
            visibility = view.visibility,
            listener = rezeroListener(view)
        )
        synchronized(held) { held[view] = entry }
        // A view that already measures 0x0 needs neither a params write nor a layout request; it is
        // still recorded and gets the re-zero listener for a later vendor restore (R30 perf addendum 2).
        if (params.width != 0 || params.height != 0) {
            params.width = 0
            params.height = 0
            runCatching { view.layoutParams = params }
            runCatching { view.requestLayout() }
        }
        runCatching { view.addOnLayoutChangeListener(entry.listener) }
    }

    /** Restores the exact original width/height and visibility; idempotent. */
    fun release(view: View) {
        val entry = synchronized(held) { held.remove(view) } ?: return
        runCatching { view.removeOnLayoutChangeListener(entry.listener) }
        val params = view.layoutParams
        if (params != null) {
            params.width = entry.width
            params.height = entry.height
            runCatching { view.layoutParams = params }
        }
        if (view.visibility != entry.visibility) {
            runCatching { view.visibility = entry.visibility }
        }
        runCatching { view.requestLayout() }
    }

    /** Releases every held battery; used by the engine on stop/detach. */
    fun releaseAll() {
        val views = synchronized(held) { held.keys.toList() }
        for (view in views) release(view)
    }

    fun heldCount(): Int = synchronized(held) { held.size }

    /**
     * "Once" re-zero: a vendor layout or visibility pass that restores a non-zero width/height is
     * answered with one more zero assignment, and the flag stops a loop if the vendor insists again.
     */
    private fun rezeroListener(view: View): View.OnLayoutChangeListener =
        View.OnLayoutChangeListener { changedView, _, _, _, _, _, _, _, _ ->
            val entry = synchronized(held) { held[view] } ?: return@OnLayoutChangeListener
            if (entry.rezeroed) return@OnLayoutChangeListener
            val params = changedView.layoutParams ?: return@OnLayoutChangeListener
            if (params.width == 0 && params.height == 0) return@OnLayoutChangeListener
            entry.rezeroed = true
            params.width = 0
            params.height = 0
            runCatching { changedView.layoutParams = params }
            runCatching { changedView.requestLayout() }
        }
}
