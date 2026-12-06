package io.github.kvmy666.duostatusbar

import android.content.Context
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Starts the Rive runtime — including the half the library cannot do for itself in this process.
 *
 * Verified against rive-android **11.17.1** (upgraded from 10.2.0). 11.17.1 still does not initialise
 * itself: its AAR manifest removes the AndroidX-Startup entry
 * (`<meta-data android:name="…RiveInitializer" tools:node="remove"/>`, identical to 10.2.0).
 * `RiveInitializer.create()` is byte-for-byte `Rive.init(context, RendererType.Rive)`, and `Rive.init`
 * still asks the platform loader for `librive-android.so` against the package of the Context it is
 * handed. In 11.17.1 it assigns `defaultRendererType` before that load, but the load is still resolved
 * against *the Context's* package, so `RiveInitializer` remains the wrong entry point here.
 *
 * Inside the SystemUI process that loader cannot work: it is handed the SystemUI Context
 * (com.android.systemui), which ships no `librive-android.so`. In 10.2.0 the throw happened before
 * `defaultRendererType` was assigned, leaving null in the static that `Renderer`'s generated constructor
 * reads (`type = Rive.getDefaultRendererType()`) with no null check; the null travelled into native
 * `Renderer.make()` → SIGSEGV. That is what broke SystemUI on the first Phase 3 attempt: not a missing
 * try/catch (every call site is guarded), but a native fault, which no Kotlin handler can intercept.
 *
 * So this class performs the same three steps itself, with the broken line replaced by something that
 * works here:
 *
 *   1. `System.load(absolutePath)` on the module's own `.so` files — Phase 0's P-03 probe proved this
 *      works inside SystemUI where `loadLibrary` does not. C++ runtime before `librive-android.so`.
 *   2. `defaultRendererType = RendererType.Canvas`, so the static is never null. 11.17.1 still declares
 *      it as `private static app.rive.runtime.kotlin.core.RendererType` (non-final; javap), and
 *      `getDefaultRendererType()` is still an instance method. `Canvas` is chosen deliberately:
 *      `RiveAnimationView` is a `TextureView`-based surface, and `Canvas` is the backend that does not
 *      depend on the device's GL path being reachable from a system process.
 *   3. `initializeCppEnvironment()`, the public wrapper around the private native `cppInitialize()`.
 *      javap on 11.17.1 shows `public static final void initializeCppEnvironment()`; 10.2.0 declared it
 *      as an instance method. The call below therefore checks `Modifier.isStatic` and passes `null` for
 *      the static form (invoking a static `Method` with an instance is legal but misleading).
 *
 * `RiveInitializer` is deliberately never called: its first step is wrong for this process, and the
 * original failure there is precisely what left the null behind.
 *
 * Returns true only when the renderer type reads back non-null and the native environment came up, and
 * never throws: a false result makes callers use the no-native renderer instead (FR-21).
 */
internal object RiveInit {

    private const val TAG = "DuoSB"
    private const val MODULE_PACKAGE = "io.github.kvmy666.duostatusbar"
    private const val RIVE_CLASS = "app.rive.runtime.kotlin.core.Rive"
    private const val TYPE_CLASS = "app.rive.runtime.kotlin.core.RendererType"

    @Volatile
    private var result: Boolean? = null

    /** Idempotent: safe to call from an Application and again from a view factory. */
    fun ensure(context: Context): Boolean {
        result?.let { return it }
        synchronized(this) {
            result?.let { return it }
            val ok = try {
                loadNativeLibraries(context) && finishInitialisation()
            } catch (t: Throwable) {
                StageTrace.stop("rive", "init_throw")
                L.stack("RiveInit.ensure", t)
                false
            }
            result = ok
            return ok
        }
    }

    /** Step 1: load the module's own libraries by absolute path. */
    private fun loadNativeLibraries(context: Context): Boolean {
        val nativeDir = context.packageManager
            .getApplicationInfo(MODULE_PACKAGE, 0)
            .nativeLibraryDir
            ?: run {
                L.e("no nativeLibraryDir for $MODULE_PACKAGE")
                return false
            }
        val libs = File(nativeDir).listFiles { f -> f.name.endsWith(".so") }
        if (libs.isNullOrEmpty()) {
            L.e("no .so files in $nativeDir")
            return false
        }
        var loaded = 0
        for (lib in libs.sortedBy { if (it.name.contains("c++")) 0 else 1 }) {
            try {
                System.load(lib.absolutePath)
                loaded++
                L.i("native loaded: ${lib.name}")
            } catch (t: Throwable) {
                // "already loaded in this process" lands here on a second call and is harmless.
                L.w("native ${lib.name}: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return loaded > 0
    }

    /** Steps 2 and 3: the half of `Rive.init` that ReLinker's failure skips. */
    private fun finishInitialisation(): Boolean {
        val riveClass = Class.forName(RIVE_CLASS)
        val instance = riveClass.getField("INSTANCE").get(null) ?: return false
        val canvas = Class.forName(TYPE_CLASS).getField("Canvas").get(null) ?: return false

        val field: Field = riveClass.getDeclaredField("defaultRendererType")
        field.isAccessible = true
        field.set(null, canvas)

        // 10.2.0 declared initializeCppEnvironment() as an instance method; 11.17.1 makes it
        // `public static final` (javap). Handle both so the runtime is initialised either way.
        val initialize = riveClass.getMethod("initializeCppEnvironment")
        if (Modifier.isStatic(initialize.modifiers)) {
            initialize.invoke(null)
        } else {
            initialize.invoke(instance)
        }

        val readBack = riveClass.getMethod("getDefaultRendererType").invoke(instance)
        if (readBack == null) {
            L.e("defaultRendererType is still null - refusing to create a Rive view")
            return false
        }
        L.i("Rive runtime ready: defaultRendererType=$readBack")
        return true
    }
}
