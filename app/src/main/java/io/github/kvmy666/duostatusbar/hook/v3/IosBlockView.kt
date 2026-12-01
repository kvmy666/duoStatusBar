package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Canvas
import android.view.View
import io.github.kvmy666.duostatusbar.hook.IosMapping

/**
 * The v3 block canvas: one view per surface, attached once and drawn on state change only.
 *
 * The view is a pure sink: [setBlock] stores the latest state/metrics, updates the combined
 * accessibility description and invalidates only when the visual input actually differs. It writes no
 * layout params and never resizes a live view (AGENTS C2); [onMeasure] reports the geometry's own
 * `drawWidth x drawHeight`, so the owner sizes the view once at attach.
 *
 * Design §9/§10: `importantForAccessibility=YES`, not clickable/focusable, one combined node. The
 * description is [IosV3Accessibility.combined] (SIM 1/SIM 2 names, never a number). UNVERIFIED: no v3
 * device capture yet; the composed block's iPhone parity is unproven.
 */
internal class IosBlockView(context: Context) : View(context) {

    private var state: IosV3BlockState? = null
    private var metrics: IosV3Metrics? = null
    private var lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD
    private var percentInside: Boolean = false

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
        IosBlockRenderer.draw(canvas, currentState, currentMetrics, lowThreshold, percentInside)
    }

    /** Clears the snapshot, metrics and description; the view draws and measures nothing afterwards. */
    fun teardown() {
        state = null
        metrics = null
        contentDescription = null
        invalidate()
    }
}
