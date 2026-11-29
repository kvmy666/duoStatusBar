package io.github.kvmy666.duostatusbar.ui

/**
 * BUG-5/6: the app preview may only embed a live Rive view when it can actually draw one.
 *
 * Three independent conditions are required:
 *  - **native** — [io.github.kvmy666.duostatusbar.RiveInit.ensure] came up (the release APK may be
 *    installed on a host ABI that has no `librive-android.so`, so a `RiveAnimationView` constructor
 *    would throw `UnsatisfiedLinkError`).
 *  - **surface** — the host screen is resumed, so a `TextureView` surface exists to render into
 *    (creating/starting one while paused is what produced the RenderThread "no surface" abort).
 *  - **budget** — a free slot in the resource budget (a page with many cards must not hold sixteen
 *    live `TextureView`s at once).
 *
 * This is a runtime-capability/resource decision, never a device, model, brand or ABI check.
 */
internal const val MAX_LIVE_RIVE_PREVIEWS = 2

internal fun shouldUseRivePreview(
    nativeAvailable: Boolean,
    surfaceReady: Boolean,
    budgetGranted: Boolean
): Boolean = nativeAvailable && surfaceReady && budgetGranted

/**
 * A small, thread-safe cap on simultaneously live Rive preview views.
 *
 * It is a resource budget: the caller acquires one slot per composed live view and releases it when
 * that view leaves the composition. It says nothing about the host device.
 */
internal class RivePreviewBudget(private val max: Int = MAX_LIVE_RIVE_PREVIEWS) {

    private var live = 0

    @Synchronized
    fun tryAcquire(): Boolean {
        if (live >= max) return false
        live++
        return true
    }

    @Synchronized
    fun release() {
        if (live > 0) live--
    }

    @Synchronized
    fun liveCount(): Int = live

    @Synchronized
    fun resetForTest() {
        live = 0
    }
}

internal val rivePreviewBudget = RivePreviewBudget()
