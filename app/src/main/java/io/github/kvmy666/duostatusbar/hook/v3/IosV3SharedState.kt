package io.github.kvmy666.duostatusbar.hook.v3

/**
 * Process-global merge of the RAW gateway reads, shared by every surface's [IosV3StateSource].
 *
 * Evidence (`report/x2/diagnostics-dump.txt`, `test1.mp4` 13.4 s): the QS block's own gateway can
 * read empty sims / no Wi-Fi at birth while the HOME block already has both, so each surface projected
 * a different set and the block drew partial icons (84-92: signal+wifi fade, battery stays). Merging
 * the raw reads before projection lets a newly born or re-shown block draw the same
 * signal/wifi/battery set as the bar that has been up.
 *
 * A genuinely present read always wins: a `WifiSample` with `on = false` replaces the last sample, so
 * Wi-Fi-off is real, not stale. The raw reads carry no phone number or SSID; this object never logs a
 * value.
 */
internal object IosV3SharedState {

    private var last: IosV3Raw? = null

    /**
     * Folds [raw] into the last known read and stores the result.
     *
     * A missing battery or a null Wi-Fi sample is always filled from the last read. Cellular values
     * are carried only when [IosV3Raw.simsComplete] is false: a complete empty SIM list is a real SIM
     * removal and must replace the old rows, and a complete read with 0/false label inputs is genuine
     * (so a real 5G -> LTE drop clears the label). A `WifiSample` is non-null even when off, so a
     * genuine Wi-Fi-off read replaces the last one.
     */
    @Synchronized
    fun merge(raw: IosV3Raw): IosV3Raw {
        val previous = last ?: run {
            last = raw
            return raw
        }
        val incompleteCellular = !raw.simsComplete
        val carriedSims = incompleteCellular && previous.sims.isNotEmpty()
        val merged = raw.copy(
            battery = raw.battery ?: previous.battery,
            sims = if (raw.sims.isEmpty() && carriedSims) previous.sims else raw.sims,
            wifi = raw.wifi ?: previous.wifi,
            displayOverride = if (incompleteCellular && raw.displayOverride == 0) {
                previous.displayOverride
            } else {
                raw.displayOverride
            },
            dataNetworkType = if (incompleteCellular && raw.dataNetworkType == 0) {
                previous.dataNetworkType
            } else {
                raw.dataNetworkType
            },
            nrConnected = if (incompleteCellular && !raw.nrConnected) {
                previous.nrConnected
            } else {
                raw.nrConnected
            },
            // The merged rows are trustworthy when the new read was complete or the previous rows
            // filled the gap; a later partial read can still merge against them.
            simsComplete = raw.simsComplete || carriedSims
        )
        last = merged
        return merged
    }

    /** Drops the remembered read so a stale state cannot cross a runtime restart or a test. */
    @Synchronized
    fun reset() {
        last = null
    }

    internal fun resetForTest() = reset()
}

/**
 * The pieces this state actually draws, in the trace's `sig,wifi,bat` order.
 *
 * Battery is always drawn. Signal is drawn for any SIM row or airplane mode; Wi-Fi is drawn only when
 * it is not off. Shared by the engine's trace snapshot so the trace and the block agree.
 */
internal fun IosV3BlockState.piecesMask(): String = buildString {
    if (sims.isNotEmpty() || airplane) append("sig")
    if (wifi.state != IosV3WifiState.OFF) {
        if (isNotEmpty()) append(',')
        append("wifi")
    }
    if (isNotEmpty()) append(',')
    append("bat")
}
