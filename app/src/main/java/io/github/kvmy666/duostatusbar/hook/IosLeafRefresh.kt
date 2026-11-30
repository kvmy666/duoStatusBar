package io.github.kvmy666.duostatusbar.hook

import android.view.View
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.Collections
import java.util.Optional
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R25 L2-1: the visual slot leaves that carry the Wi-Fi, cell and data-type glyphs.
 *
 * They are ordinary `ImageView`s, not `StatusBarIconView`s:
 * - measured layouts: `reverse/decoded/samsung/res/layout/samsung_status_bar_wifi_group_inner.xml:10`
 *   (`wifi_signal`), `.../samsung_status_bar_mobile_signal_group_inner.xml:10,16`
 *   (`mobile_type`, `mobile_signal`);
 * - runtime: `AnimatedImageView id=wifi_signal 51x39` and `ImageView id=mobile_type 39x39` under
 *   `mobile_combo` (`duo-report-20261130-182617/diagnostics-dump.txt:133-156`), the A075F home bar
 *   `wifi_signal 36x26` / `mobile_signal 24x26` (`duo-report-20261129-194635/diagnostics.txt:814,831`);
 * - the ids are part of [StockIconKey.INNER_IDS], i.e. the composite's inner parts, never a hideable
 *   icon of their own.
 *
 * `AnimatedImageView.setImageResource` returns early when `mDrawableId == resId`
 * (`AnimatedImageView.smali:281-301`), so a leaf that loaded the stock resource before the iOS map
 * was published never sees the map. Clearing the drawable resets that id
 * (`:259-268`), and the next `setImageResource` goes through `Resources` again.
 */
internal enum class IosLeafRole(val slot: String, val idName: String) {
    WIFI("wifi", "wifi_signal"),
    CELL("mobile", "mobile_signal"),
    DATA_TYPE("data", "mobile_type")
}

/** Why a role leaf could not be owned; keep the set closed so the log stays greppable. */
internal enum class IosLeafSkipReason(val token: String) {
    NO_ID("no_id"),
    NO_PACKAGE("no_package"),
    NOT_MAPPED("not_mapped")
}

/** The measured role id names are lower-case resource entries; only an exact match is a leaf. */
internal fun iosLeafRole(idName: String?): IosLeafRole? {
    if (idName == null) return null
    for (role in IosLeafRole.values()) {
        if (role.idName == idName) return role
    }
    return null
}

/**
 * The one decision for a role leaf.
 *
 * With the engine active only a mapped id (or a glyph already on the view) is reloaded, so a stock leaf
 * the map does not own is never replaced by another stock copy. With the engine inactive every leaf
 * that still has an id is reloaded once, restoring the stock drawable through `Resources`. A leaf with
 * no id cannot be asked for a resource and is left untouched.
 */
internal fun shouldReloadLeaf(engineActive: Boolean, mapped: Boolean, glyph: Boolean, id: Int): Boolean {
    if (id <= 0) return false
    if (glyph) return true
    return if (engineActive) mapped else true
}

/**
 * R25 L2-1: records the last resource id requested for a role leaf, without drawing anything.
 *
 * `ImageView.setImageResource` is the single funnel every leaf uses; `AnimatedImageView` overrides it
 * but delegates to `super` for a new id, so the base after-hook sees the id even for the measured
 * `AnimatedImageView`. Recording is limited to views whose `id` resolves to one of the role entry names.
 * Everything is guarded: the hook never throws and never touches the view tree.
 */
internal object IosLeafBinds {

    private val installed = AtomicBoolean(false)

    /** Last requested resource id per leaf. Weak keys: a recycled view is not a leak. */
    private val ids = Collections.synchronizedMap(WeakHashMap<View, Int>())

    /** One guarded reflection attempt per view for the measured `mDrawableId` field. */
    private val reflected = Collections.synchronizedMap(WeakHashMap<View, Int>())

    /**
     * `view -> role?`; keyed by the view, never by `view.id` alone. Every app package publishes the
     * same `0x7f...` ids, so two leaves in different packages can share a numeric id but not a role.
     * The role name is resolved once per view; weak keys mean a recycled view is not a leak.
     */
    private val roles = Collections.synchronizedMap(WeakHashMap<View, Optional<IosLeafRole>>())

    /**
     * Installs the process-wide `ImageView.setImageResource` recorder. This must happen before the
     * status bar inflates (see [IosStatusIconRefresh.install]): a leaf that bound earlier has no
     * record and cannot be recovered.
     */
    fun install() {
        if (!installed.compareAndSet(false, true)) return
        try {
            XposedHelpers.findAndHookMethod(
                ImageView::class.java,
                "setImageResource",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        record(param)
                    }
                }
            )
        } catch (t: Throwable) {
            IosV2Log.failureOnce("leaf.hook", t)
        }
    }

    private fun record(param: XC_MethodHook.MethodHookParam) {
        try {
            val view = param.thisObject as? View ?: return
            // Every ImageView bind in the process funnels through this after-hook; the measured cost
            // is one id comparison, so an anonymous image (id 0) returns before any lookup work.
            if (view.id == 0) return
            val id = param.args?.firstOrNull() as? Int ?: return
            if (id <= 0) return
            if (roleFor(view) == null) return
            ids[view] = id
        } catch (_: Throwable) {
            // A recorder must never be the reason a bind fails.
        }
    }

    /** The role of [view] by its resource entry name, cached per view; null when it is not a leaf. */
    internal fun roleFor(view: View): IosLeafRole? {
        val id = view.id
        if (id == 0) return null
        val cached = roles[view]
        if (cached != null) return cached.orElse(null)
        val role = try {
            iosLeafRole(view.resources.getResourceEntryName(id))
        } catch (_: Throwable) {
            null
        }
        roles[view] = Optional.ofNullable(role)
        return role
    }

    /**
     * The last id the leaf asked `Resources` for. The recorder must be installed before the bar
     * inflates: a leaf that bound earlier has no record. Only the measured `AnimatedImageView` carries
     * a private `mDrawableId` field, so that field is read once as a fallback; a plain `ImageView`
     * (`mobile_type`) declares no such field, and an unrecorded plain leaf therefore stays stock and is
     * reported `NO_ID`. A clean miss is 0.
     */
    internal fun lastId(view: View): Int {
        ids[view]?.let { return it }
        reflected[view]?.let { return it }
        val value = try {
            val field = view.javaClass.getDeclaredField("mDrawableId")
            field.isAccessible = true
            field.getInt(view)
        } catch (_: Throwable) {
            0
        }
        reflected[view] = value
        return value
    }

    /**
     * Reloads one leaf from `Resources`: clearing the drawable is what defeats the measured
     * `mDrawableId` short-circuit. No geometry call is made here; the size owner is `IosSlotLayout`.
     */
    internal fun reloadLeaf(view: ImageView, id: Int): Boolean {
        if (id <= 0) return false
        return try {
            view.setImageDrawable(null)
            view.setImageResource(id)
            true
        } catch (t: Throwable) {
            IosV2Log.failureOnce("leaf.reload", t)
            false
        }
    }

    /** Once-per-process reason for a role leaf that stays stock. */
    internal fun reportSkip(role: IosLeafRole, reason: IosLeafSkipReason) {
        try {
            IosV2Log.once("leaf-skip:${role.slot}:${reason.token}") {
                L.i("ios v2 leaf skip slot=${role.slot} reason=${reason.token}")
            }
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------------------------ test seams

    internal fun recordForTest(view: View, id: Int) {
        ids[view] = id
    }

    /** Seeds the role cache for [view]; Robolectric resources do not carry the measured names. */
    internal fun roleForTest(view: View, idName: String?): IosLeafRole? {
        val role = iosLeafRole(idName)
        if (view.id != 0) roles[view] = Optional.ofNullable(role)
        return role
    }

    internal fun resetForTest() {
        ids.clear()
        reflected.clear()
        roles.clear()
    }
}
