package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import io.github.kvmy666.duostatusbar.hook.DuoStockHold

/**
 * Measures the stock Wi-Fi/mobile drawable's *drawn* ink, not the stock icon box.
 *
 * R30 fix 3 evidence: the owner's phone logs `v3 size: source=STOCK_ICON px=63.0 surface=home`
 * (`phone-v3b/m.txt:397`, keyguard `:403`) while the brief says the Wi-Fi/mobile drawn ink is ~35 px
 * and equals V2's size. The system dump can only prove the boxes (`sysui-dump.txt:37386` battery
 * `31,0-117,63`; `:37346` wifi_signal `3,0-73,51`; `:37362` mobile_signal `0,6-60,57`), so the ink is
 * rasterised at runtime and logged by the resolver instead of being hard-coded.
 *
 * Every reflection/draw call is guarded; this must never throw into System UI. No logging here: the
 * size resolver logs the one line per source+surface.
 */
internal object IosV3Ink {

    /** The measured ink height, the stock icon box it lived in, and which fallback produced it. */
    data class Ink(val px: Int, val boxPx: Int, val source: String)

    /** A barycentric alpha threshold: anti-aliased fringes below this are padding, not ink. */
    private const val MIN_ALPHA = 24

    /** A status-bar icon is tiny; cap the raster so a broken layout cannot allocate a huge bitmap. */
    private const val MAX_RASTER = 256

    /**
     * Finds the first visible stock Wi-Fi or mobile leaf under [root], then measures the drawable of
     * the `wifi_signal`/`mobile_signal` ImageView inside it (or the first visible ImageView with a
     * drawable). [battery] is excluded as a candidate and supplies the box only if the leaf has none.
     */
    fun measure(root: View, battery: View?): Ink? = runCatching {
        // R32b: a stock node that Duo still holds (or a stock leaf the vendor has hidden) must never
        // feed the size owner. On a Duo -> iOS switch the hold is released in the same turn and the
        // layout frame has not run yet; measuring it produced the stale 97x17 home bar. Reject it and
        // leave the host unproven/stock instead of caching a stale box.
        if (!stockAnchorUsable(battery)) return@runCatching null
        val candidate = candidate(root, battery) ?: return@runCatching null
        val leaf = candidate.first
        val token = candidate.second
        if (!stockLeafUsable(leaf)) return@runCatching null
        val boxPx = leaf.height.takeIf { it > 0 }
            ?: battery?.height?.takeIf { it > 0 }
            ?: return@runCatching null
        val image = icon(leaf, token) ?: return@runCatching null
        val measured = ink(image, boxPx) ?: return@runCatching null
        Ink(measured.first, boxPx, measured.second)
    }.getOrNull()

    /**
     * R32b: the adopted battery anchor must be VISIBLE and not owned by [DuoStockHold]. Its box may
     * legitimately be 0x0 (the keyguard battery draws through a child), so size is not required here;
     * the leaf below carries the real ink box.
     */
    private fun stockAnchorUsable(view: View?): Boolean {
        if (view == null) return true
        return view.visibility == View.VISIBLE && !heldByDuo(view)
    }

    /**
     * R32b: the measured Wi-Fi/mobile leaf must be VISIBLE, laid out and not owned by [DuoStockHold].
     * The hold keeps INVISIBLE nodes laid out, so visibility/size alone is not enough; a held node's
     * stale bounds (or a GONE intrinsic) must not become the stock ink.
     */
    private fun stockLeafUsable(view: View): Boolean =
        view.visibility == View.VISIBLE && view.width > 0 && view.height > 0 && !heldByDuo(view)

    /** True when [view] or any ancestor is held (directly or through [DuoStockHold]'s pinned size). */
    private fun heldByDuo(view: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (DuoStockHold.holds(node) || DuoStockHold.pinnedSize(node) != null) return true
            node = node.parent as? View
        }
        return false
    }

    private fun candidate(root: View, battery: View?): Pair<View, String>? {
        IosV3HideRouter.wifiNodes(root).firstOrNull { it !== battery }?.let {
            return it to "wifi_signal"
        }
        IosV3HideRouter.mobileNodes(root).firstOrNull { it !== battery }?.let {
            return it to "mobile_signal"
        }
        return null
    }

    private fun icon(leaf: View, token: String): ImageView? {
        val images = ArrayList<ImageView>(4)
        collectImages(leaf, images)
        if (images.isEmpty()) return null
        // The named signal view is the drawable the stock status bar actually shows; a GONE named view
        // can still carry the icon (the dump shows the leaf drawing while inner views report GONE), so
        // visibility is only required for the generic fallback.
        return images.firstOrNull { nameContains(it, token) && it.drawable != null }
            ?: images.firstOrNull { isVisible(it) && it.drawable != null }
    }

    private fun collectImages(view: View, out: MutableList<ImageView>) {
        if (view is ImageView) out += view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collectImages(view.getChildAt(index), out)
        }
    }

    private fun nameContains(view: View, token: String): Boolean = runCatching {
        val id = view.id
        id != View.NO_ID && id != 0 &&
            view.resources.getResourceEntryName(id).contains(token, ignoreCase = true)
    }.getOrDefault(false)

    private fun isVisible(view: View): Boolean =
        view.visibility == View.VISIBLE && view.width > 0 && view.height > 0

    private fun ink(image: ImageView, boxPx: Int): Pair<Int, String>? {
        val drawable = image.drawable
        if (drawable != null) {
            val drawn = rasterInk(image, drawable)
            if (drawn != null && drawn > 0 && drawn <= boxPx) return drawn to "alpha"
        }
        return fallback(image, drawable, boxPx)
    }

    /**
     * `intrinsicHeight` -> ImageView height -> leaf height, exactly as the brief's ladder. The first
     * positive value wins; a zero fallback means no measurement.
     */
    private fun fallback(image: ImageView, drawable: Drawable?, boxPx: Int): Pair<Int, String>? {
        drawable?.intrinsicHeight?.takeIf { it > 0 }?.let { return it to "intrinsic" }
        image.height.takeIf { it > 0 }?.let { return it to "view" }
        boxPx.takeIf { it > 0 }?.let { return it to "leaf" }
        return null
    }

    /**
     * Renders the drawable into a capped ARGB_8888 bitmap at the view's measured size and scans the
     * alpha rows. The drawable bounds are copied before and restored exactly in `finally`; the live
     * view is never mutated. Any failure (recycled drawable, no raster support) returns null.
     */
    private fun rasterInk(image: ImageView, drawable: Drawable): Int? {
        val width = image.width.takeIf { it > 0 } ?: image.measuredWidth
        val height = image.height.takeIf { it > 0 } ?: image.measuredHeight
        if (width <= 0 || height <= 0) return null
        val rasterWidth = width.coerceAtMost(MAX_RASTER)
        val rasterHeight = height.coerceAtMost(MAX_RASTER)
        val old = Rect(drawable.bounds)
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(rasterWidth, rasterHeight, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, rasterWidth, rasterHeight)
            drawable.draw(Canvas(bitmap))
            scanInk(bitmap)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { drawable.bounds = Rect(old) }
            runCatching { bitmap?.recycle() }
        }
    }

    /** (maxY-minY+1) over every row that has at least one pixel with alpha >= [MIN_ALPHA]. */
    private fun scanInk(bitmap: Bitmap): Int {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return 0
        val row = IntArray(width)
        var minY = -1
        var maxY = -1
        for (y in 0 until height) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            var hit = false
            for (pixel in row) {
                if ((pixel ushr 24) >= MIN_ALPHA) {
                    hit = true
                    break
                }
            }
            if (hit) {
                if (minY < 0) minY = y
                maxY = y
            }
        }
        return if (minY < 0) 0 else maxY - minY + 1
    }
}
