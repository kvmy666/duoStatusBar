package io.github.kvmy666.duostatusbar.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers

/**
 * Proof screenshots for the R33 UI surfaces, rendered under Robolectric.
 *
 * The PNGs are evidence only: they are written to [R33_SCREENSHOT_DIR] (or
 * `build/r33-ui-screenshots`) and are never added to the repository. The content is the real
 * composition; when `captureToImage` cannot copy a Robolectric window, the same decor view is
 * drawn into a bitmap instead, so a screenshot can not silently become a hand-built mock.
 *
 * GlassQuality is pinned to its documented emulator path before the first composition: these tests
 * run on a software renderer, and the live RuntimeShader path is both unnecessary and unstable
 * there. The static glass path is the one the app ships for that renderer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Ignore("Evidence-only light/dark capture; set R33_SCREENSHOT_DIR and remove this line to run it.")
class R33UiScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outputDir: File by lazy {
        val configured = System.getenv("R33_SCREENSHOT_DIR")
        val dir = if (configured.isNullOrBlank()) "build/r33-ui-screenshots" else configured
        File(dir).absoluteFile
    }

    private val failures = mutableListOf<String>()

    @Before
    fun setUp() {
        // GlassQuality.isEmulator is read once, when the object is first touched. Pin the Build
        // fields Robolectric exposes so the documented software-renderer fallback is selected.
        runCatching {
            ReflectionHelpers.setStaticField(Build::class.java, "HARDWARE", "ranchu")
            ReflectionHelpers.setStaticField(Build::class.java, "FINGERPRINT", "generic/robolectric")
        }
        assertTrue("could not create screenshot directory $outputDir", outputDir.isDirectory || outputDir.mkdirs())
    }

    @Test
    fun `pages light`() = capturePages(dark = false)

    @Test
    fun `pages dark`() = capturePages(dark = true)

    @Test
    fun `menu light`() = captureMenu(dark = false)

    @Test
    fun `menu dark`() = captureMenu(dark = true)

    @Test
    fun `ios editor light`() = captureIosEditor(dark = false)

    @Test
    fun `ios editor dark`() = captureIosEditor(dark = true)

    @Test
    fun `ios card light`() = captureIosCard(dark = false)

    @Test
    fun `ios card dark`() = captureIosCard(dark = true)

    @Test
    fun `sliders light`() = captureSliders(dark = false)

    @Test
    fun `sliders dark`() = captureSliders(dark = true)

    /**
     * DuoShell can not be captured under Robolectric: its navigation selector draws a
     * `Highlight` through a RuntimeShader, which the software renderer rejects. The shell is
     * therefore bypassed and the exact page composables are rendered individually, as the task's
     * fallback allows. The pages do not contain the selector, so their decor can be copied safely.
     */
    private fun capturePages(dark: Boolean) {
        val suffix = if (dark) "dark" else "light"
        val page = mutableStateOf(0)
        // These pages include endless indicators (the iOS preview loop, the root-manager GIF and the
        // settings status poll). They are not "busy" for a screenshot, but they never let the test
        // clock auto-advance settle; pause the clock and pump a few frames explicitly.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DuoTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                        when (page.value) {
                            0 -> DuoHomeScreen()
                            1 -> CustomizationPage()
                            2 -> DuoReportScreen(autoReport = false, onToggleAutoReport = {})
                            else -> DuoSettingsScreen(
                                showCustomization = false,
                                autoReport = false,
                                onToggleAutoReport = {}
                            )
                        }
                    }
                }
            }
        }

        step("home-$suffix") {
            pumpFrames()
            captureDirect("home-$suffix")
        }

        step("custom-$suffix") {
            page.value = 1
            pumpFrames()
            captureDirect("custom-$suffix")
        }

        step("report-$suffix") {
            page.value = 2
            pumpFrames()
            captureDirect("report-$suffix")
        }

        step("settings-$suffix") {
            page.value = 3
            pumpFrames()
            captureDirect("settings-$suffix")
        }

        checkFailures()
    }

    /** Advances the paused clock a few frames and drains the main looper, without waiting for idle. */
    private fun pumpFrames(frames: Int = 4) {
        repeat(frames) {
            compose.mainClock.advanceTimeByFrame()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    private fun captureDirect(name: String) {
        val decor = compose.activity.window.decorView
        // The paused clock does not run Robolectric's view traversal; measure and lay out the
        // decor explicitly so the newly composed page reaches the canvas.
        val dm = decor.resources.displayMetrics
        val width = if (dm.widthPixels > 0) dm.widthPixels else 720
        val height = if (dm.heightPixels > 0) dm.heightPixels else 1600
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        writePng(name, bitmap)
    }

    /**
     * The shell is unavailable, so the menu is rendered alone in a Box. Opening it and its restart
     * confirmation are real interactions; the test never confirms the restart and always cancels.
     */
    private fun captureMenu(dark: Boolean) {
        val suffix = if (dark) "dark" else "light"
        compose.setContent {
            DuoTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize().padding(8.dp)) {
                        DuoTopLeftMenu(onRestart = {})
                    }
                }
            }
        }

        step("menu-open-$suffix") {
            compose.onNodeWithContentDescription("Menu").performClick()
            compose.onNodeWithText("Restart System UI").assertExists()
            compose.waitForIdle()
            captureWindow("menu-open-$suffix", dialog = false)
        }

        step("restart-confirm-$suffix") {
            try {
                compose.onNodeWithText("Restart System UI").performClick()
                compose.onNodeWithText("Restart System UI?").assertExists()
                compose.waitForIdle()
                captureWindow("restart-confirm-$suffix", dialog = true)
            } finally {
                // Never confirm the restart.
                runCatching { compose.onNodeWithText("Cancel").performClick() }
                compose.waitForIdle()
            }
        }

        checkFailures()
    }

    private fun captureIosEditor(dark: Boolean) {
        val suffix = if (dark) "dark" else "light"
        compose.setContent {
            DuoTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                        IosV3LivePreviewScreen(
                            settings = DuoSettings(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE),
                            onUpdate = {},
                            onBack = {},
                            moduleDump = ""
                        )
                    }
                }
            }
        }

        step("ios-editor-$suffix") { capture("ios-editor-$suffix") }
        checkFailures()
    }

    private fun captureIosCard(dark: Boolean) {
        val suffix = if (dark) "dark" else "light"
        compose.setContent {
            DuoTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp)
                        ) {
                            IosModeSection(
                                settings = DuoSettings(),
                                onUpdate = {},
                                matches = SearchGate { true },
                                iosAvailable = true
                            )
                        }
                    }
                }
            }
        }

        step("ios-card-$suffix") { capture("ios-card-$suffix") }
        step("ios-preview-dark-frame-$suffix") {
            // IosPreviewPane sleeps 2200 ms between frames; the next frame is the dark one.
            compose.mainClock.advanceTimeBy(2_300)
            compose.waitForIdle()
            capture("ios-preview-dark-frame-$suffix")
        }
        checkFailures()
    }

    private fun captureSliders(dark: Boolean) {
        val suffix = if (dark) "dark" else "light"
        compose.setContent {
            DuoTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CompositionLocalProvider(LocalGlassBackdrop provides rememberLayerBackdrop()) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            listOf(0.2f, 0.5f, 0.9f).forEach { value ->
                                LiquidGlassSlider(
                                    value = value,
                                    range = 0f..1f,
                                    steps = 0,
                                    contentDescription = "Demo",
                                    onValueChange = {}
                                )
                            }
                        }
                    }
                }
            }
        }

        step("sliders-$suffix") { capture("sliders-$suffix") }
        checkFailures()
    }

    private fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            val message = "$name: ${t::class.java.name}: ${t.message}"
            failures += message
            println("R33-UI capture failed: $message")
            t.printStackTrace()
        }
    }

    private fun checkFailures() {
        if (failures.isNotEmpty()) {
            throw AssertionError("R33-UI screenshots failed: ${failures.joinToString(" | ")}")
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = rootOrDecor()
        writePng(name, bitmap)
    }

    private fun captureWindow(name: String, dialog: Boolean) {
        compose.waitForIdle()
        val decor = compose.activity.window.decorView
        // Do not draw the activity decor with a software Canvas: the shell's navigation selector
        // needs a RuntimeShader. The page bitmap (or the safe decor of a page without a selector)
        // comes from the same helper as the normal captures, and only the popup/dialog is drawn here.
        val out = rootOrDecor().copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)

        val extra = extraWindow(dialog, decor)
        if (extra == null) {
            println("R33-UI: no secondary window found for $name; keeping the page behind it")
            writePng(name, out)
            return
        }

        layoutWindow(extra, out.width, out.height)
        if (extra.width <= 0 || extra.height <= 0) {
            writePng(name, out)
            return
        }
        val overlay = Bitmap.createBitmap(extra.width, extra.height, Bitmap.Config.ARGB_8888)
        extra.draw(Canvas(overlay))

        val isDialog = dialog || extra === ShadowDialog.getLatestDialog()?.window?.decorView
        val (x, y) = if (isDialog) {
            ((out.width - overlay.width) / 2).coerceAtLeast(0) to
                ((out.height - overlay.height) / 2).coerceAtLeast(0)
        } else {
            val lp = extra.layoutParams as? WindowManager.LayoutParams
            (lp?.x ?: 0).coerceAtLeast(0) to (lp?.y ?: 0).coerceAtLeast(0)
        }
        canvas.drawBitmap(overlay, x.toFloat(), y.toFloat(), null)
        writePng(name, out)
    }

    private fun rootOrDecor(): Bitmap {
        if (!rootCaptureDisabled) {
            try {
                val image = compose.onRoot().captureToImage().asAndroidBitmap()
                if (!image.isBlank()) return image
                println("R33-UI: captureToImage returned a blank bitmap; using the decor fallback")
            } catch (t: Throwable) {
                println(
                    "R33-UI: captureToImage unavailable, using the decor fallback: " +
                        "${t::class.java.name}: ${t.message}"
                )
            }
            rootCaptureDisabled = true
        }
        val decor = compose.activity.window.decorView
        layoutActivity(decor)
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        return bitmap
    }

    private fun writePng(name: String, bitmap: Bitmap) {
        val file = File(outputDir, "$name.png")
        file.outputStream().use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                "PNG encoding failed for $file"
            }
        }
        check(file.length() > 0L) { "screenshot is empty: $file" }
        println("R33-UI screenshot: ${file.absolutePath} ${bitmap.width}x${bitmap.height} ${file.length()} bytes")
    }

    private fun Bitmap.isBlank(): Boolean {
        if (width <= 0 || height <= 0) return true
        val stepX = (width / 16).coerceAtLeast(1)
        val stepY = (height / 16).coerceAtLeast(1)
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                if ((getPixel(x, y) ushr 24) != 0) return false
                x += stepX
            }
            y += stepY
        }
        return true
    }

    private fun layoutActivity(decor: View) {
        if (decor.width > 0 && decor.height > 0) return
        val dm = decor.resources.displayMetrics
        val width = if (dm.widthPixels > 0) dm.widthPixels else 1080
        val height = if (dm.heightPixels > 0) dm.heightPixels else 2400
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
    }

    private fun layoutWindow(view: View, baseWidth: Int, baseHeight: Int) {
        if (view.width > 0 && view.height > 0) return
        val lp = view.layoutParams
        view.measure(
            sizeSpec(lp?.width, baseWidth),
            sizeSpec(lp?.height, baseHeight)
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun sizeSpec(size: Int?, base: Int): Int = when {
        size == ViewGroup.LayoutParams.MATCH_PARENT ->
            View.MeasureSpec.makeMeasureSpec(base, View.MeasureSpec.EXACTLY)
        size != null && size > 0 ->
            View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        else ->
            View.MeasureSpec.makeMeasureSpec(base, View.MeasureSpec.AT_MOST)
    }

    /** The popup/dialog root, which is a second window and therefore absent from the activity decor. */
    private fun extraWindow(dialog: Boolean, decor: View): View? {
        if (dialog) {
            ShadowDialog.getLatestDialog()?.window?.decorView?.let { return it }
        }
        val fromShadow = runCatching {
            (Shadows.shadowOf(compose.activity.windowManager) as? ShadowWindowManagerImpl)?.getViews()
        }.getOrNull()
        fromShadow?.lastOrNull { it !== decor && it.isShown && !it.isBlankWindow() }?.let { return it }
        return windowManagerGlobalRoots().lastOrNull { it !== decor && it.isShown }
    }

    private fun View.isBlankWindow(): Boolean = width <= 0 && height <= 0

    /**
     * Fallback for the secondary-window lookup: WindowManagerGlobal keeps every attached root view.
     * Reading it through reflection is test-only; the app never calls this.
     */
    private fun windowManagerGlobalRoots(): List<View> = runCatching {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val instance = cls.getMethod("getInstance").invoke(null)
        val field = cls.getDeclaredField("mViews").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(instance) as? List<View>).orEmpty()
    }.getOrDefault(emptyList())

    private companion object {
        /**
         * Once Robolectric proves it cannot copy a window through captureToImage, every later
         * screenshot uses the same real decor view instead of waiting for the same timeout again.
         */
        @Volatile
        private var rootCaptureDisabled = false
    }
}
