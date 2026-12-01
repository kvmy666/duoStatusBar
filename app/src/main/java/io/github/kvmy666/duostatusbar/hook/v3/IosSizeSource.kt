package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.content.res.Resources
import android.graphics.Rect
import android.view.View
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import kotlin.math.roundToInt

/**
 * The v3 ink size source chain (brainstorm Q5, design §8, contract R29-L1 task A).
 *
 * Only the measured stock icon height is proof of the host's own size; the rest is a documented
 * ladder, most reliable first:
 *
 *  1. [IosV3SizeSource.STOCK_ICON] - the stock battery/Wi-Fi/cell height measured just before the
 *     hide. Owner's list, item 1 (Q5).
 *  2. [IosV3SizeSource.STATUS_BAR_ICON_SIZE] - Android's own `status_bar_icon_size` dimen, item 2.
 *  3. [IosV3SizeSource.BAR_HEIGHT_RATIO] - bar height x `44.4/63`. Evidence: `IosSlotLayout`'s
 *     design row is `63 px` at `1272 px` and the design battery body is `44.4 px`
 *     (`hook/IosSlotLayout.kt:61`, `:71`, `:193`).
 *  4. [IosV3SizeSource.CLOCK] - the host clock cap x `1.08`, the R11 size owner
 *     (`hook/IosSlotLayout.kt:78`). Last resort: a theme/font can move it (Q5).
 *  5. [IosV3SizeSource.NONE] - every input was unusable; the caller keeps the legacy metrics.
 *
 * The chain is pure and does no rounding: the caller rounds to pixels. Non-finite and
 * non-positive inputs are rejected so a broken read never becomes a zero-pixel element.
 */
internal enum class IosV3SizeSource { STOCK_ICON, STATUS_BAR_ICON_SIZE, BAR_HEIGHT_RATIO, CLOCK, NONE }

internal data class IosV3Size(
    val source: IosV3SizeSource,
    val px: Float,
    val detail: String
)

internal object IosV3SizeChain {

    private const val TAG = "v3 size"

    /** Design battery body / row ratio: `44.4 / 63` (evidence `hook/IosSlotLayout.kt:61,71,193`). */
    private const val BAR_HEIGHT_TO_INK = 44.4f / 63f

    /** R11 size owner: battery body ink is `1.08 x` the host clock cap (`hook/IosSlotLayout.kt:78`). */
    private const val CLOCK_CAP_TO_INK = 1.08f

    /** `detail` is a short log field, never a dump. */
    private const val MAX_DETAIL = 64

    fun resolve(
        stockIconHeightPx: Int?,
        statusBarIconSizePx: Float?,
        barHeightPx: Int?,
        clockCapPx: Float?
    ): IosV3Size {
        stockIconHeightPx?.takeIf { it > 0 }?.let { px ->
            return IosV3Size(IosV3SizeSource.STOCK_ICON, px.toFloat(), "stock-icon ${px}px")
        }
        statusBarIconSizePx?.takeIf { it.isFinite() && it > 0f }?.let { px ->
            return IosV3Size(
                IosV3SizeSource.STATUS_BAR_ICON_SIZE,
                px,
                describe("status_bar_icon_size", px)
            )
        }
        barHeightPx?.takeIf { it > 0 }?.let { height ->
            val px = height * BAR_HEIGHT_TO_INK
            if (px.isFinite() && px > 0f) {
                return IosV3Size(
                    IosV3SizeSource.BAR_HEIGHT_RATIO,
                    px,
                    describe("bar-height", px, " (44.4/63)")
                )
            }
        }
        clockCapPx?.takeIf { it.isFinite() && it > 0f }?.let { cap ->
            val px = cap * CLOCK_CAP_TO_INK
            if (px.isFinite() && px > 0f) {
                return IosV3Size(IosV3SizeSource.CLOCK, px, describe("clock-cap", px, " (x1.08)"))
            }
        }
        return IosV3Size(IosV3SizeSource.NONE, 0f, "none")
    }

    private fun describe(label: String, px: Float, note: String = ""): String {
        val rounded = (px * 10f).roundToInt() / 10f
        return "$label ${rounded}px$note".take(MAX_DETAIL)
    }

    /** Stable one-shot key; a test pins it so a refactor cannot silently re-log every bind. */
    internal fun logKey(source: IosV3SizeSource, surfaceKey: String): String =
        "v3-size:${source.name}:$surfaceKey"

    internal fun line(source: IosV3Size, surfaceKey: String): String =
        "$TAG: source=${source.source} px=${source.px} surface=$surfaceKey"
}

/**
 * Reads the chain inputs from the live Android objects. The engine calls [resolve] only while iOS v3
 * is active, so a healthy OxygenOS v2 path never pays for it and never logs (Q5).
 *
 * @param systemUiPackage the vendor SystemUI package used for the second `status_bar_icon_size` try.
 * @param stockHeight measured stock icon height before hiding; the callback keeps this class free of
 *        the hide path.
 */
internal class IosV3SizeResolver(
    private val systemUiPackage: String,
    private val stockHeight: () -> Int?
) {

    private val once = LogOnce()

    /**
     * Test seam for the Android dimen read. Production leaves it null and resolves the real
     * resource; a unit test can pin the dp->px value without relying on the sandbox resource table.
     */
    internal var dimensionPxOverride: ((Context) -> Float?)? = null

    fun resolve(context: Context, barRoot: View?, clockView: TextView?): IosV3Size {
        val stock = stockHeight()
        val statusBar = if (dimensionPxOverride != null) {
            dimensionPxOverride?.invoke(context)
        } else {
            readStatusBarIconSizePx(context)
        }
        val barHeight = barRoot?.height?.takeIf { it > 0 }
        val clockCap = clockView?.let { clockCapPx(it) }?.takeIf { it > 0f }
        return IosV3SizeChain.resolve(stock, statusBar, barHeight, clockCap)
    }

    /**
     * Logs the chosen source once per source+surface. The engine calls this only when v3 draws, so a
     * v2 run never sees a line here.
     */
    fun logOnce(source: IosV3Size, surfaceKey: String) {
        once.once(IosV3SizeChain.logKey(source.source, surfaceKey)) {
            L.i(IosV3SizeChain.line(source, surfaceKey))
        }
    }

    private fun readStatusBarIconSizePx(context: Context): Float? {
        androidStatusBarIconSizePx(context.resources)?.let { return it }
        return vendorStatusBarIconSizePx(context)
    }

    private fun androidStatusBarIconSizePx(res: Resources): Float? {
        val id = try {
            res.getIdentifier(STATUS_BAR_ICON_SIZE, "dimen", "android")
        } catch (t: Throwable) {
            0
        }
        return dimensionPx(res, id)
    }

    private fun vendorStatusBarIconSizePx(context: Context): Float? {
        // Same-process Resources first, then the SystemUI package's own Resources. Both are guarded:
        // a missing vendor dimen falls through to the bar-height ratio, never throws into SystemUI.
        val direct = try {
            context.resources.getIdentifier(STATUS_BAR_ICON_SIZE, "dimen", systemUiPackage)
        } catch (t: Throwable) {
            0
        }
        dimensionPx(context.resources, direct)?.let { return it }

        val vendor = try {
            context.createPackageContext(systemUiPackage, 0)
        } catch (t: Throwable) {
            null
        } ?: return null
        val id = try {
            vendor.resources.getIdentifier(STATUS_BAR_ICON_SIZE, "dimen", systemUiPackage)
        } catch (t: Throwable) {
            0
        }
        return dimensionPx(vendor.resources, id)
    }

    /**
     * `Resources.getDimension` applies the display's density to a dp dimen, i.e. it performs the
     * dp->px step with `displayMetrics.density`. 0 or an unusable value is "unresolved".
     */
    private fun dimensionPx(res: Resources, id: Int): Float? {
        if (id == 0) return null
        val px = try {
            res.getDimension(id)
        } catch (t: Throwable) {
            return null
        }
        return px.takeIf { it.isFinite() && it > 0f }
    }

    /** Same rule as `IosSlotLayout.clockCapPx`: "0", then "H"; reimplemented locally, not shared. */
    private fun clockCapPx(clock: TextView): Float {
        val paint = clock.paint ?: return 0f
        val bounds = Rect()
        return try {
            paint.getTextBounds("0", 0, 1, bounds)
            if (bounds.height() > 0) {
                bounds.height().toFloat()
            } else {
                paint.getTextBounds("H", 0, 1, bounds)
                if (bounds.height() > 0) bounds.height().toFloat() else 0f
            }
        } catch (t: Throwable) {
            0f
        }
    }

    internal companion object {
        private const val STATUS_BAR_ICON_SIZE = "status_bar_icon_size"

        /** The one-shot key for a resolved size, stable per source and surface. */
        internal fun logKey(source: IosV3SizeSource, surfaceKey: String): String =
            IosV3SizeChain.logKey(source, surfaceKey)
    }
}
