package io.github.kvmy666.duostatusbar.hook.locate

import io.github.kvmy666.duostatusbar.hook.DuoSeat

/**
 * The one size rule the Duo host uses, layered over the pure [DuoSeat] maths: a pending ink (`0` or
 * less) returns `0` so an unmeasurable battery never creates a host, and both the side and the height
 * are floored so a tiny ink cannot produce a degenerate box. A cap below [MIN_SIDE_PX] is treated as
 * "no cap".
 */
object HostSize {

    const val MIN_SIDE_PX = 15
    const val MIN_HEIGHT_PX = 17

    fun sidePx(inkWidthPx: Int, sizePercent: Int, designStyle: String, capPx: Int): Int {
        if (inkWidthPx <= 0) return 0
        val cap = if (capPx >= MIN_SIDE_PX) capPx else 0
        return maxOf(DuoSeat.sidePx(inkWidthPx, sizePercent, designStyle, cap), MIN_SIDE_PX)
    }

    fun heightPx(sidePx: Int): Int = maxOf(DuoSeat.heightPx(sidePx), MIN_HEIGHT_PX)
}
