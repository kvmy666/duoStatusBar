package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Color
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge

/** A tint colour and the stock source it came from (`text`/`image`/`background`/`seed`). */
internal data class IosV3Tint(val color: Int, val source: String)

/**
 * Reads the stock icon colour for the v3 block (`.pm/R28-report.md` Q4 tint matrix;
 * `.pm/out-r28/attach-points.md` §5 and §10 `tintSeed`).
 *
 * [seed] reads the node's own colour: a `TextView.currentTextColor`, an `ImageView.imageTintList`, a
 * background tint, then a compound-drawable tint. A fully transparent colour is not a colour, and an
 * unreadable node seeds white (`source=seed`) rather than guessing black.
 *
 * [pick] is the AGENTS.md M17 boundary: `onDarkChanged` carries a float intensity and an int tint, but
 * HyperOS 3 passes the intensity as an Int too. Only an Int whose alpha byte is non-zero can be a
 * resolved ARGB colour, so 0..255 intensities are skipped. No float is ever returned.
 */
internal object IosV3TintReader {

    fun seed(node: View): IosV3Tint {
        if (node is TextView) {
            val text = node.currentTextColor
            if (opaque(text)) return IosV3Tint(text, "text")
        }
        if (node is ImageView) {
            val image = node.imageTintList?.defaultColor
            if (opaque(image)) return IosV3Tint(image ?: Color.WHITE, "image")
        }
        val background = node.backgroundTintList?.defaultColor
        if (opaque(background)) return IosV3Tint(background ?: Color.WHITE, "background")
        if (node is TextView) {
            val compound = node.compoundDrawableTintList?.defaultColor
            if (opaque(compound)) return IosV3Tint(compound ?: Color.WHITE, "image")
        }
        return IosV3Tint(Color.WHITE, "seed")
    }

    /** First Int argument with a non-zero alpha byte (AGENTS M17); floats/intensities are ignored. */
    fun pick(args: Array<Any?>): Int? {
        for (argument in args) {
            if (argument is Int && ((argument ushr 24) and 0xFF) != 0) return argument
        }
        return null
    }

    private fun opaque(color: Int?): Boolean = color != null && ((color ushr 24) and 0xFF) != 0
}

/**
 * Installs one `onDarkChanged` hook and returns its unhook, or null when the method is absent. The sink
 * receives the invoked instance (`param.thisObject`) so a receiver can tell its own node apart.
 */
internal typealias IosV3TintHookInstaller =
    (Class<*>, String, (Any?, Array<Any?>) -> Unit) -> (() -> Unit)?

/**
 * The seam around `XposedBridge.hookAllMethods`. The default is the real hook; unit tests replace it
 * because the Xposed API on the Robolectric classpath is a stub that throws. [reset] restores the real one.
 */
internal object IosV3TintHooks {

    internal val default: IosV3TintHookInstaller = { cls, method, sink ->
        try {
            val hooks = XposedBridge.hookAllMethods(
                cls,
                method,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            sink(param.thisObject, param.args)
                        } catch (_: Throwable) {
                        }
                    }
                }
            )
            if (hooks.isEmpty()) {
                null
            } else {
                {
                    for (hook in hooks) {
                        try {
                            hook.unhook()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    @Volatile
    internal var install: IosV3TintHookInstaller = default

    internal fun reset() {
        install = default
    }
}

/**
 * Registers the same `onDarkChanged` receiver the stock battery receives (attach-points §5), walking the
 * node's class hierarchy once so a vendor base class is found too.
 *
 * [attach] is best-effort and guarded: it returns false when the method is absent or the hook cannot be
 * installed, and never writes a setting or disturbs the stock bar. [detach] unhooks and is idempotent.
 * The callback path reuses [IosV3TintReader.pick], so an intensity Int is never taken for a tint.
 */
internal class IosV3TintReceiver(val onTint: (Int) -> Unit) {

    private var unhook: (() -> Unit)? = null
    private var attachedNode: View? = null

    @Synchronized
    fun attach(node: View): Boolean {
        detach()
        attachedNode = node
        var cls: Class<*>? = node.javaClass
        while (cls != null) {
            val handle = try {
                IosV3TintHooks.install(cls, METHOD, ::dispatch)
            } catch (_: Throwable) {
                null
            }
            if (handle != null) {
                unhook = handle
                return true
            }
            if (cls == View::class.java) break
            cls = cls.superclass
        }
        attachedNode = null
        return false
    }

    @Synchronized
    fun detach() {
        val pending = unhook
        unhook = null
        attachedNode = null
        if (pending != null) {
            try {
                pending()
            } catch (_: Throwable) {
            }
        }
    }

    private fun dispatch(thisObject: Any?, args: Array<Any?>) {
        // The hook matches the class, so a keyguard/shade instance fires here too: ignore any other node.
        if (thisObject !== attachedNode) return
        IosV3TintReader.pick(args)?.let(onTint)
    }

    private companion object {
        const val METHOD = "onDarkChanged"
    }
}
