package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas

/**
 * The host-facing renderer contract from design §2: paint the current Duo frame into any host canvas
 * at a known size. Lane 1 defines the production `HostRenderer` in `hook/v3`; this local name is the
 * additive stand-in R36b-L2 compiles against, and the integration job swaps it.
 */
internal interface DuoHostRendererContract {
    fun draw(canvas: Canvas, width: Int, height: Int)
}
