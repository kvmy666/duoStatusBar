package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import kotlin.math.roundToInt

/**
 * The v3 ink size source (brainstorm Q5, design §8, contract R29-L1 task A, R30 fix 3, R31 fix 5,
 * R38 item 2).
 *
 * R31 fix 5 makes the decided rule literal: **only** the measured stock Wi-Fi/mobile ink may produce
 * a block size. R38 item 2 supersedes it for the no-ink case: the row's own clock cap steps in there
 * (R11 `icon ink = 1.08 x clock cap`), because the stock Wi-Fi/mobile leaf is not measured while the
 * row has a clock (six field users: `owner=- source=NONE`). [IosV3SizeSource.STATUS_BAR_ICON_SIZE]
 * and [IosV3SizeSource.BAR_HEIGHT_RATIO] stay in the enum for wire compatibility but are never
 * chosen. The old 70 px `status_bar_icon_size` fallback is the forbidden value; with neither ink nor
 * a clock cap the source is [IosV3SizeSource.NONE] and the caller refuses to attach so the stock
 * icons stay whole. Stock ink always wins over the clock cap.
 *
 * The chain is pure and does no rounding except the documented `1.08 x cap` ink: the caller rounds
 * the returned size to pixels. Non-finite and non-positive inputs are rejected so a broken read never
 * becomes a zero-pixel element.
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

/**
 * R39-KG item 1: shares a clock-resolved size across surfaces the same way [IosV3SizeSource.STOCK_INK]
 * is shared, so a keyguard with no measurable stock ink and no clock reuses the home clock size
 * instead of resolving [IosV3SizeSource.NONE].
 *
 * Root cause this fixes: [IosV3Engine.resolvedSize] published only STOCK_INK as a process-wide owner
 * (formerly lines 1911-1938), so a keyguard with no ink and no clock resolved NONE, the attach gate
 * refused `size_none` (line 820) and [IosVerdict] turned one failed surface into device broken.
 *
 * Home wins; otherwise the first measured clock is kept. Pure: no Android objects, no logging.
 */
internal object IosV3SizeShare {

    /** Stamps an own STOCK_INK or CLOCK measurement with its owner; anything else is returned unchanged. */
    fun own(size: IosV3Size, surface: IosV3Surface, surfaceKey: String): IosV3Size {
        if (size.source != IosV3SizeSource.STOCK_INK && size.source != IosV3SizeSource.CLOCK) {
            return size
        }
        return size.copy(
            ownerSurface = if (surface == IosV3Surface.HOME) "home" else "first",
            reusedBy = surfaceKey
        )
    }

    /** Publishes a CLOCK candidate: home always wins, else the first clock is kept. */
    fun publishClock(owner: IosV3Size?, size: IosV3Size, surface: IosV3Surface): IosV3Size? {
        if (size.source != IosV3SizeSource.CLOCK) return owner
        if (owner == null || surface == IosV3Surface.HOME) return size
        return owner
    }

    /** Reuses a published CLOCK owner for [surfaceKey]; null for any other source or no owner. */
    fun reuseClock(owner: IosV3Size?, surfaceKey: String): IosV3Size? {
        val clock = owner ?: return null
        if (clock.source != IosV3SizeSource.CLOCK) return null
        return clock.copy(
            ownerSurface = clock.ownerSurface.takeIf { it != "-" } ?: "first",
            reusedBy = surfaceKey
        )
    }
}

internal object IosV3SizeChain {

    private const val TAG = "v3 size"

    /** `detail` is a short log field, never a dump. */
    private const val MAX_DETAIL = 64

    /**
     * Production target ink as a multiple of the row clock cap (R11: iPhone 41/38 = 1.079).
     */
    private const val CLOCK_INK_RATIO = 1.08f

    /**
     * [stockInkPx] is the drawn stock icon ink; [boxPx] is the stock icon box for the log only (0 when
     * unknown). [clockCapPx] is the row clock's `"0"`/`"H"` text height. R31 fix 5 / R38 item 2: the
     * measured stock ink wins; with no ink a finite, positive clock cap produces `1.08 x cap` ink;
     * otherwise the source is [IosV3SizeSource.NONE].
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
        clockCapPx?.takeIf { it.isFinite() && it > 0f }?.let { cap ->
            val ink = (cap * CLOCK_INK_RATIO).roundToInt().coerceAtLeast(1)
            return IosV3Size(
                IosV3SizeSource.CLOCK,
                ink.toFloat(),
                "clock-cap ${cap.roundToInt()}px".take(MAX_DETAIL),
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
 * R38 item 2 / R11: the row clock's cap, measured exactly as v2 did it
 * (`TextView.paint.getTextBounds("0")`, fallback `"H"`). The text size is already set by the row, so
 * the bounds height is the cap in pixels. Null when the clock is missing or the read throws/zeros.
 */
internal object IosV3ClockCap {
    fun of(view: TextView): Float? = runCatching {
        val rect = Rect()
        view.paint.getTextBounds("0", 0, 1, rect)
        val zero = rect.height().toFloat()
        if (zero > 0f) return@runCatching zero
        view.paint.getTextBounds("H", 0, 1, rect)
        rect.height().toFloat().takeIf { it > 0f }
    }.getOrNull()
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
     * R31 fix 5 / R38 item 2: production resolution reads the measured stock ink, else the row
     * clock's cap. The bar root stays in the signature for callers; the 70 px dimen fallback is gone.
     */
    @Suppress("UNUSED_PARAMETER")
    fun resolve(context: Context, barRoot: View?, clockView: TextView?): IosV3Size {
        val stockInk = runCatching { stockInkPx() }.getOrNull()
        val stockBox = runCatching { stockBoxPx() }.getOrNull()
        val cap = runCatching { clockView?.let(IosV3ClockCap::of) }.getOrNull()
        return IosV3SizeChain.resolve(stockInk, stockBox, null, null, cap)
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
