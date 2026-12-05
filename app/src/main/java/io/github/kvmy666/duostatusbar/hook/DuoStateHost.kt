package io.github.kvmy666.duostatusbar.hook

import android.view.View
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType

/**
 * The narrow surface [DuoStateMonitor] drives.
 *
 * The host-based [DuoRuntime] implements it. Keeping the monitor on an interface is what lets the
 * runtime be constructed and proven without an injected-view tree.
 */
internal interface DuoStateHost {

    val duo: DuoElement?

    fun tintProbeFor(element: DuoElement): View?

    fun render(v: DuoVisual, fgFor: ((DuoElement) -> Int)? = null)

    fun eventEnabled(type: LiveEventType): Boolean

    fun setElementsVisible(visible: Boolean)

    fun refreshBurnIn()

    fun shakeAll()

    fun setDownloadTap(active: Boolean, onTap: () -> Unit)

    fun revealAll(ms: Int)

    fun resetThrash()

    fun reapplyHiding()

    val burnInEnabled: Boolean
    val downloadProgressEnabled: Boolean
    val arrivalEnabled: Boolean
    val revealMs: Int
    val departureEnabled: Boolean
    val middleSlot: String
    val animationsEnabled: Boolean
    val iconColor: String
    val simChoice: String
    val showChargingBolt: Boolean
    val showPercent: Boolean
    val percentHeight: Int
    val showAirplane: Boolean
    val showDnd: Boolean
    val showWifiGlyph: Boolean
    val showCellDots: Boolean
    val wifiDots: Boolean
    val dndMode: String
    val chargingEnabled: Boolean
}

/**
 * The part of [DuoStateMonitor] the runtime owns. The monitor is the real implementation; a test can
 * inject a counter to prove the runtime starts exactly one instance without registering receivers.
 */
internal interface DuoMonitorControl {
    fun start(features: FeatureSet)
    fun apply(features: FeatureSet)
    fun stop()

    /** The bar's icon colour changed; redraw in the matching colour (FR-15b). */
    fun onBarAppearanceChanged()

    fun onFlashlightChanged(enabled: Boolean)

    fun onUnlock()

    fun onScreenshot(source: String = "TakeScreenshotExecutorImpl")
}
