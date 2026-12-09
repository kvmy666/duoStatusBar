package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.HostProbe

/**
 * R43 item 2: the read-only `host probe:` lines for the diagnostics dump.
 *
 * One line per registered host, built from [HostGateRuntime.active]'s [HostProbe] snapshot. It adds no
 * log line on its own, is called once per dump (never per frame), and never changes the existing
 * `duo row:`/`v3 host:`/`duo host:` text. No active host gate means no lines, so a dump taken before
 * the module attaches is byte-identical to the old one.
 */
internal object HostDrawProbe {

    /**
     * The probe lines for the active registry, or an empty list when no mode owns the gate. A failure
     * reading the snapshot only drops the lines; the rest of the dump is unaffected.
     */
    fun lines(): List<String> {
        val probes = runCatching { HostGateRuntime.active?.probes() }.getOrNull() ?: return emptyList()
        return probes.map { format(it) }
    }

    /**
     * `host probe: surface=<label without leading duo-> label=<label> drawHookEntered=N
     * dispatchDrawHookEntered=N rendererDrawn=N willNotDraw=<bool> layerType=<int>
     * hardwareAccelerated=<bool> size=WxH`.
     */
    internal fun format(probe: HostProbe): String {
        val surface = probe.label.removePrefix("duo-")
        return "host probe: surface=$surface label=${probe.label} " +
            "drawHookEntered=${probe.drawHookEntered} " +
            "dispatchDrawHookEntered=${probe.dispatchDrawHookEntered} " +
            "rendererDrawn=${probe.rendererDrawn} " +
            "willNotDraw=${probe.willNotDraw} layerType=${probe.layerType} " +
            "hardwareAccelerated=${probe.hardwareAccelerated} " +
            "size=${probe.width}x${probe.height}"
    }
}
