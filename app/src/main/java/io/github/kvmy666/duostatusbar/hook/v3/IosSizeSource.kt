package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce

/**
 * The v3 ink size source (brainstorm Q5, design §8, contract R29-L1 task A, R30 fix 3, R31 fix 5).
 *
 * R31 fix 5 makes the decided rule literal: **only** the measured stock Wi-Fi/mobile ink may produce
 * a block size. [IosV3SizeSource.STATUS_BAR_ICON_SIZE], [IosV3SizeSource.BAR_HEIGHT_RATIO] and
 * [IosV3SizeSource.CLOCK] stay in the enum for wire compatibility but are never chosen. The old
 * 70 px `status_bar_icon_size` fallback is the forbidden value; when no ink is measurable the source
 * is [IosV3SizeSource.NONE] and the caller refuses to attach so the stock icons stay whole.
 *
 * The chain is pure and does no rounding: the caller rounds to pixels. Non-finite and non-positive
 * inputs are rejected so a broken read never becomes a zero-pixel element.
 */
internal enum class IosV3SizeSource { STOCK_INK, STATUS_BAR_ICON_SIZE, BAR_HEIGHT_RATIO, CLOCK, NONE }

internal data class IosV3Size(
    val source: IosV3SizeSource,
    val px: Float,
    val detail: String,
    /** The ink in whole pixels, for the log line. */
    val inkPx: Int? = null,
    /** The stock icon box when known, else 0; never the size source. */
    val boxPx: Int? = null,
    /** The surface that measured this size: `home` for the home bar, `first` for a first measure. */
    val ownerSurface: String = "-",
    /** The surface consuming this size; equals [ownerSurface] for its own measurement. */
    val reusedBy: String = "-"
)

internal object IosV3SizeChain {

    private const val TAG = "v3 size"

    /** `detail` is a short log field, never a dump. */
    private const val MAX_DETAIL = 64

    /**
     * [stockInkPx] is the drawn stock icon ink; [boxPx] is the stock icon box for the log only (0 when
     * unknown). R31 fix 5: every other input is ignored; a missing/zero ink is [IosV3SizeSource.NONE].
     */
    @Suppress("UNUSED_PARAMETER")
    fun resolve(
        stockInkPx: Int?,
        boxPx: Int?,
        statusBarIconSizePx: Float?,
        barHeightPx: Int?,
        clockCapPx: Float?
    ): IosV3Size {
        val box = boxPx?.takeIf { it > 0 } ?: 0
        stockInkPx?.takeIf { it > 0 }?.let { ink ->
            return IosV3Size(
                IosV3SizeSource.STOCK_INK,
                ink.toFloat(),
                "stock-ink ${ink}px box ${box}px".take(MAX_DETAIL),
                ink,
                box
            )
        }
        return IosV3Size(IosV3SizeSource.NONE, 0f, "none", 0, box)
    }

    /**
     * Stable one-shot key; values are part of it so the attach pass's real measurement is not
     * suppressed by a pre-attach line on the same source/surface, and an owner change is not hidden.
     */
    internal fun logKey(source: IosV3Size, surfaceKey: String): String =
        "v3-size:${source.source.name}:$surfaceKey:ink=${source.inkPx ?: 0}:box=${source.boxPx ?: 0}" +
            ":owner=${source.ownerSurface}:reused=${source.reusedBy}"

    /**
     * The exact line the owner greps:
     * `v3 size: owner=<home|first> source=STOCK_INK inkPx=<n> boxPx=<n> reusedBy=<surface> surface=<surface>`.
     * A raw STOCK_INK resolved without an explicit owner is the surface's own measurement.
     */
    internal fun line(source: IosV3Size, surfaceKey: String): String {
        val ownStockInk = source.source == IosV3SizeSource.STOCK_INK
        val owner = if (ownStockInk && source.ownerSurface == "-") surfaceKey else source.ownerSurface
        val reusedBy = if (ownStockInk && source.reusedBy == "-") surfaceKey else source.reusedBy
        return "$TAG: owner=$owner source=${source.source} inkPx=${source.inkPx ?: 0} " +
            "boxPx=${source.boxPx ?: 0} reusedBy=$reusedBy surface=$surfaceKey"
    }
}

/**
 * Reads the chain inputs from the live Android objects. The engine calls [resolve] only while iOS v3
 * is active, so a healthy OxygenOS v3 path never pays for it and never logs (Q5).
 *
 * @param systemUiPackage retained for call-site compatibility; R31 fix 5 no longer reads any dimen.
 * @param stockInkPx the cached drawn stock ink measured before hiding; the callback keeps this class
 *        free of the hide/measure path.
 * @param stockBoxPx the stock icon box for the log only; 0/null when unknown.
 */
internal class IosV3SizeResolver(
    @Suppress("UNUSED_PARAMETER") systemUiPackage: String,
    private val stockInkPx: () -> Int? = { null },
    private val stockBoxPx: () -> Int? = { null }
) {

    private val once = LogOnce()

    /**
     * R31 fix 5: production resolution reads only the measured stock ink. The bar root/clock are kept
     * in the signature for callers, but they can never produce a size (the 70 px fallback is gone).
     */
    @Suppress("UNUSED_PARAMETER")
    fun resolve(context: Context, barRoot: View?, clockView: TextView?): IosV3Size {
        val stockInk = runCatching { stockInkPx() }.getOrNull()
        val stockBox = runCatching { stockBoxPx() }.getOrNull()
        return IosV3SizeChain.resolve(stockInk, stockBox, null, null, null)
    }

    /**
     * Logs the chosen source once per source+surface+values. The engine calls this only when v3 draws,
     * so a v3 run never sees a line here.
     */
    fun logOnce(source: IosV3Size, surfaceKey: String) {
        once.once(IosV3SizeChain.logKey(source, surfaceKey)) {
            L.i(IosV3SizeChain.line(source, surfaceKey))
        }
    }

    internal companion object {
        /** The one-shot key for a resolved size, stable per source, surface, ink, box and owner. */
        internal fun logKey(source: IosV3Size, surfaceKey: String): String =
            IosV3SizeChain.logKey(source, surfaceKey)
    }
}
