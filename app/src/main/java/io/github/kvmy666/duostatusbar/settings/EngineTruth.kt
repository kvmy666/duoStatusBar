package io.github.kvmy666.duostatusbar.settings

/**
 * F4: what the module is *really* drawing for the selected engine.
 *
 * The drawing card used to print the stored [engineMode] as if it were the drawing in use. On the P2
 * runtime the bar draws Canvas whatever the setting says, so the module's status line is the truth:
 * `renderer=` says what is drawing, `rendererReason=`/`riveBind=` say why a Canvas renderer was used.
 *
 * The parsing is plain Kotlin (no Android dependency) so the UI can be tested on the JVM and the card
 * never claims Rive while Canvas draws.
 */
data class EngineTruth(
    /** The stored engine setting: `auto`, `rive` or `canvas`. */
    val engineMode: String,
    /** The renderer the module reported, or null when the status carried no such fact. */
    val renderer: String?,
    /** Why the module drew Canvas; null when it gave no reason (never invented here). */
    val reason: String?
) {

    /** The stored setting asks for Rive but the module is drawing with Canvas. */
    val mismatch: Boolean
        get() = engineMode == DuoPrefs.ENGINE_RIVE &&
            renderer.equals(RENDERER_CANVAS, ignoreCase = true)

    /** True when the module reports no renderer at all (`none` or a missing/blank fact). */
    val waitingForModule: Boolean
        get() = renderer.isNullOrBlank() || renderer.equals(RENDERER_NONE, ignoreCase = true)

    /**
     * The line the card shows. Strings are supplied by the caller so resource access stays in the
     * Composable (and this stays JVM-testable).
     *
     * - Rive setting + Canvas renderer: "Animated is drawing with Canvas: <reason>"; the reason is the
     *   one the status carried, and the no-reason wording is used when the status had none.
     * - Rive setting + no renderer: "Animated is waiting for the module"; this is the path that must
     *   stop the old "Using Animated" claim when the module never attached.
     * - Everything else: the existing "Using Animated/Compatible/Automatic" wording.
     */
    fun display(
        usingFormat: String,
        riveLabel: String,
        canvasLabel: String,
        autoLabel: String,
        canvasFormat: String,
        canvasNoReason: String,
        waiting: String
    ): String = when {
        mismatch -> reason?.let { canvasFormat.format(it) } ?: canvasNoReason
        engineMode == DuoPrefs.ENGINE_RIVE && waitingForModule -> waiting
        else -> usingFormat.format(
            when (engineMode) {
                DuoPrefs.ENGINE_RIVE -> riveLabel
                DuoPrefs.ENGINE_CANVAS -> canvasLabel
                else -> autoLabel
            }
        )
    }

    companion object {
        const val RENDERER_CANVAS = "Canvas"
        const val RENDERER_RIVE = "Rive"
        const val RENDERER_NONE = "none"

        private val RENDERER = Regex("""renderer=(\w+)""")
        private val REASON = Regex("""rendererReason=([\w-]+)""")
        private val RIVE_BIND = Regex("""riveBind=([\w-]+)""")

        /**
         * Reads the module status line. Reason precedence is the renderer's own reason first, then the
         * Rive bind failure, so an older module that only reports `riveBind=` still explains Canvas.
         */
        fun parse(engineMode: String, status: String): EngineTruth {
            val renderer = RENDERER.find(status)?.groupValues?.getOrNull(1)
            val reason = REASON.find(status)?.groupValues?.getOrNull(1)
                ?: RIVE_BIND.find(status)?.groupValues?.getOrNull(1)
            return EngineTruth(engineMode = engineMode, renderer = renderer, reason = reason)
        }
    }
}
