package io.github.kvmy666.duostatusbar.hook.rom

import android.content.Context
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce

/**
 * Resolves a SystemUI resource id against the ROM adapter's package, so every call site goes through
 * one place and an unreadable resources object yields 0 instead of throwing.
 */
internal object RomResources {

    private val logOnce = LogOnce()

    /**
     * The id for a resource [name] in [rom]'s SystemUI package, or 0 when it cannot be resolved.
     *
     * R25: the app process resolves ids against the module app's own resource table when it calls
     * `context.resources`, so every app-side probe (`log adapter: aosp` on a ColorOS/realme device,
     * `.pm/evidence/u1130/duo-report-20261130-103421/diagnostics.txt:49`) read the wrong table. When
     * the context is not the SystemUI package, resolve only through the SystemUI package's resources;
     * the module's own in-SystemUI context keeps the fast `context.resources` path. There is no
     * `context.resources` fallback: that table is the one that returned the wrong id, so a package the
     * context cannot see yields 0 instead.
     */
    fun id(context: Context, rom: RomAdapter, name: String): Int = try {
        val resources = if (context.packageName == rom.systemUiPackage) {
            context.resources
        } else {
            context.packageManager.getResourcesForApplication(rom.systemUiPackage)
        }
        resources.getIdentifier(name, "id", rom.systemUiPackage)
    } catch (t: Throwable) {
        logOnce.once("id:$name") {
            L.w("RomResources.id($name) failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        0
    }
}
