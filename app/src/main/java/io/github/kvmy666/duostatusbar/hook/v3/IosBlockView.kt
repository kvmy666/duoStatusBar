package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import io.github.kvmy666.duostatusbar.hook.IosMapping
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts

/**
 * The v3 block canvas: one view per surface, attached once and drawn on state change only.
 *
 * The view is a pure sink: [setBlock] stores the latest state/metrics, updates the combined
 * accessibility description and invalidates only when the visual input actually differs. The block is
 * static between those changes, so it is rasterised once into an ARGB_8888 [cache] and [onDraw] only
 * blits that bitmap; there is no per-frame path/saveLayer replay. The cache is rebuilt on every visual
 * change and reused while the size is unchanged. It is never `recycle()`d: a display list recorded from
 * an earlier [onDraw] may still be consumed by the render thread after the view dropped its reference,
 * so the bitmap is simply released to the GC on a size change or [teardown].
 *
 * A view (or any ancestor) scaled away from 1:1 is rendered directly with [IosBlockRenderer.draw]
 * instead of blitting: the bitmap would be filtered by the ancestor transform and blur, while the
 * vector renderer stays crisp. The cache is left untouched on that path.
 *
 * It writes no layout params and never resizes a live view (AGENTS C2); [onMeasure] reports the
 * geometry's own `drawWidth x drawHeight`, so the owner sizes the view once at attach.
 *
 * Design §9/§10: `importantForAccessibility=YES`, not clickable/focusable, one combined node. The
 * description is [IosV3Accessibility.combined] (SIM 1/SIM 2 names, never a number). UNVERIFIED: no v3
 * device capture yet; the composed block's iPhone parity is unproven.
 */
internal class IosBlockView(context: Context) : View(context), HostRenderer {

    private var state: IosV3BlockState? = null
    private var metrics: IosV3Metrics? = null
    private var lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD
    private var percentInside: Boolean = false

    /** The rasterised block for the current inputs; null until a non-empty size is set. */
    private var cache: Bitmap? = null

    /** Test seam: how many times the static block was rendered into [cache]. */
    private var renderCount: Int = 0

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /**
     * Stores [state]/[metrics] and invalidates only when the visual input differs. [lowThreshold] and
     * [percentInside] are renderer inputs, so they are part of the comparison; the metrics comparison is
     * the measured size, exactly the contract's rule.
     */
    fun setBlock(
        state: IosV3BlockState,
        metrics: IosV3Metrics,
        lowThreshold: Int,
        percentInside: Boolean
    ) {
        val previous = this.metrics
        val sizeChanged = previous == null ||
            previous.drawWidth != metrics.drawWidth ||
            previous.drawHeight != metrics.drawHeight
        val changed = this.state != state || sizeChanged ||
            this.lowThreshold != lowThreshold || this.percentInside != percentInside
        if (!changed) return

        this.state = state
        this.metrics = metrics
        this.lowThreshold = lowThreshold
        this.percentInside = percentInside
        contentDescription = IosV3Accessibility.combined(state, percentInside)
        if (sizeChanged) requestLayout()
        rebuildCache(sizeChanged)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val current = metrics
        if (current == null) {
            setMeasuredDimension(0, 0)
            return
        }
        setMeasuredDimension(current.drawWidth, current.drawHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val currentState = state ?: return
        val currentMetrics = metrics ?: return
        // A scaled block must stay crisp: a cached bitmap would be filtered by the ancestor transform,
        // so render through the vector path and leave the cache alone (R30 review fix 2).
        if (isScaledForDraw()) {
            IosBlockRenderer.draw(
                canvas,
                currentState,
                currentMetrics,
                lowThreshold,
                percentInside
            )
            // R42: a draw is evidence only after the renderer completed, never before save/clip.
            SurfaceFacts.noteDraw(this)
            return
        }
        // One blit; the block does not animate between setBlock changes (R30 perf addendum 2).
        val cached = cache ?: return
        canvas.drawBitmap(cached, 0f, 0f, null)
        SurfaceFacts.noteDraw(this)
    }

    /**
     * R31g host mode: draws the current block directly into [canvas] at exactly [width] x [height],
     * bypassing both the cache and the attached-view draw path.
     *
     * The host battery view is never attached to this view, so it is measured/laid out offscreen by
     * [HostGateRegistry] and this method is called from the host's `View.draw` intercept. The renderer
     * draws through the vector path (no bitmap blit), so an ancestor scale/alpha on the host canvas is
     * applied by the host itself and cannot blur a cached raster. The clip keeps the block inside the
     * exact host box. It writes no layout params and inserts nothing into the tree (AGENTS C2).
     */
    override fun draw(canvas: Canvas, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val currentState = state ?: return
        val currentMetrics = metrics ?: return
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            IosBlockRenderer.draw(
                canvas,
                currentState,
                currentMetrics,
                lowThreshold,
                percentInside
            )
            // R42: host mode never runs onDraw; stamp only a draw that actually completed. A failed
            // save/clip/render must not look like visible evidence in the report.
            SurfaceFacts.noteDraw(this)
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    /** Compatibility alias for callers/tests that still use the pre-registry name. */
    fun renderDirect(canvas: Canvas, width: Int, height: Int) = draw(canvas, width, height)

    /** True when this view or any ancestor is scaled away from 1:1, where a bitmap blit would blur. */
    private fun isScaledForDraw(): Boolean {
        var node: View? = this
        while (node != null) {
            if (node.scaleX != 1f || node.scaleY != 1f) return true
            node = node.parent as? View
        }
        return false
    }

    /** Clears the snapshot, metrics and description; the view draws and measures nothing afterwards. */
    fun teardown() {
        state = null
        metrics = null
        contentDescription = null
        clearCache()
        invalidate()
    }

    /**
     * Renders the static block once. A same-size change reuses the existing bitmap (cleared first); a
     * size change or an empty/metrics-less state drops the reference. A 0x0 block keeps no cache and
     * draws nothing, exactly as the direct renderer did.
     */
    private fun rebuildCache(sizeChanged: Boolean) {
        val currentState = state
        val currentMetrics = metrics
        if (currentState == null || currentMetrics == null ||
            currentMetrics.drawWidth <= 0 || currentMetrics.drawHeight <= 0
        ) {
            clearCache()
            return
        }
        if (sizeChanged) clearCache()
        val target = cache ?: Bitmap.createBitmap(
            currentMetrics.drawWidth,
            currentMetrics.drawHeight,
            Bitmap.Config.ARGB_8888
        ).also { cache = it }
        target.eraseColor(Color.TRANSPARENT)
        IosBlockRenderer.draw(
            Canvas(target),
            currentState,
            currentMetrics,
            lowThreshold,
            percentInside
        )
        renderCount++
    }

    private fun clearCache() {
        // Never recycle: a display list from an earlier draw may still be read by the render thread.
        // Dropping the reference lets GC reclaim the bitmap once that display list is gone.
        cache = null
    }
}
