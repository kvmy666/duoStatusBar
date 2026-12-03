package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R31g blank-host pixel proof on the emulator.
 *
 * Same contract as the Robolectric `IosV3HostPixelTest`: a real `ViewGroup` host with the vendor's
 * `WILL_NOT_DRAW` flag and a red stock child is rendered through the real
 * `ViewGroup.draw -> dispatchDraw` chain into an ARGB_8888 bitmap. The test double mirrors the
 * production dispatchDraw hook (`IosV3HostGate.drawViaHook`, then skip super), so the renderer's green
 * pixels must replace the stock red. A plain `View.draw` host and an unregistered/shared host are
 * covered too, and the vendor flag must be restored exactly.
 *
 * The v3 classes are Kotlin `internal`, so this separate androidTest module reaches them by reflection.
 * This test is part of the emulator test APK; it is not run by the unit-test gate.
 */
@RunWith(AndroidJUnit4::class)
class IosV3HostPixelInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Before
    fun setUp() {
        Gate.clear()
        Gate.markInstalledForTest()
    }

    @After
    fun tearDown() {
        Gate.clear()
    }

    private class GatedDispatchHost(context: Context) : FrameLayout(context) {
        override fun dispatchDraw(canvas: Canvas) {
            if (Gate.drawViaHook(this, canvas)) return
            super.dispatchDraw(canvas)
        }
    }

    private class GatedPlainHost(context: Context) : View(context) {
        override fun draw(canvas: Canvas) {
            if (Gate.drawViaHook(this, canvas)) return
            canvas.drawColor(STOCK_RED)
        }
    }

    private class RedFillView(context: Context) : View(context) {
        override fun draw(canvas: Canvas) {
            canvas.drawColor(STOCK_RED)
            super.draw(canvas)
        }
    }

    @Test
    fun willNotDrawViewGroupHostDispatchesTheBlock() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                val block = Gate.newBlock(context)
                val host = GatedDispatchHost(context).apply { setWillNotDraw(true) }
                host.addView(
                    RedFillView(context),
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                assertTrue(Gate.register(host, block.renderer, block.width, block.height, "home"))
                assertFalse("the hosted WILL_NOT_DRAW ViewGroup is made drawable", host.willNotDraw())
                layout(host, block.width, block.height)

                val actual = render(host, block.width, block.height)
                val green = greenishPixels(actual)
                val red = exactPixels(actual, STOCK_RED)
                println(
                    "R31g host pixel instrumented group: size=${block.width}x${block.height} " +
                        "green=$green red=$red calls=${Gate.drawCalls(host)} lastPx=" +
                        Gate.lastDrawSize(host)?.joinToString("x")
                )
                assertTrue("the renderer must paint the block, green=$green", green > 0)
                assertEquals("the stock red child must not be dispatched", 0, red)
                assertEquals(1, Gate.drawCalls(host))
                assertArrayEquals(
                    intArrayOf(block.width, block.height),
                    Gate.lastDrawSize(host)
                )

                Gate.unregister(host)
                assertTrue("the vendor WILL_NOT_DRAW flag is restored exactly", host.willNotDraw())
                assertEquals(0, Gate.drawCalls(host))
                assertNull(Gate.lastDrawSize(host))
                actual.recycle()
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) throw AssertionError("group pixel host threw", error)
    }

    @Test
    fun plainViewHostDrawIsReplacedByTheBlock() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                val block = Gate.newBlock(context)
                val host = GatedPlainHost(context).apply { setWillNotDraw(true) }
                assertTrue(Gate.register(host, block.renderer, block.width, block.height, "home"))
                assertFalse("the hosted plain View is made drawable", host.willNotDraw())
                layout(host, block.width, block.height)

                val actual = render(host, block.width, block.height)
                val green = greenishPixels(actual)
                val red = exactPixels(actual, STOCK_RED)
                println(
                    "R31g host pixel instrumented plain: size=${block.width}x${block.height} " +
                        "green=$green red=$red calls=${Gate.drawCalls(host)} lastPx=" +
                        Gate.lastDrawSize(host)?.joinToString("x")
                )
                assertTrue("the renderer must paint the block, green=$green", green > 0)
                assertEquals("the stock red draw must not run", 0, red)
                assertEquals(1, Gate.drawCalls(host))

                Gate.unregister(host)
                assertTrue("the vendor WILL_NOT_DRAW flag is restored exactly", host.willNotDraw())
                actual.recycle()
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) throw AssertionError("plain pixel host threw", error)
    }

    @Test
    fun unregisteredSharedHostStaysStock() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                val block = Gate.newBlock(context)
                val shared = GatedDispatchHost(context).apply { setWillNotDraw(false) }
                shared.addView(
                    RedFillView(context),
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                layout(shared, block.width, block.height)

                val actual = render(shared, block.width, block.height)
                val green = greenishPixels(actual)
                val red = exactPixels(actual, STOCK_RED)
                println(
                    "R31g host pixel instrumented shared: size=${block.width}x${block.height} " +
                        "green=$green red=$red calls=${Gate.drawCalls(shared)}"
                )
                assertTrue("the shared stock surface still draws its child, red=$red", red > 0)
                assertEquals("the shared surface never draws the block", 0, green)
                assertEquals(0, Gate.drawCalls(shared))
                assertNull(Gate.lastDrawSize(shared))
                actual.recycle()
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) throw AssertionError("shared pixel host threw", error)
    }

    private fun layout(view: View, width: Int, height: Int) {
        view.forceLayout()
        view.measure(exactly(width), exactly(height))
        view.layout(0, 0, width, height)
    }

    private fun render(view: View, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun greenishPixels(bitmap: Bitmap): Int = countPixels(bitmap) { pixel ->
        Color.alpha(pixel) > 0 &&
            Color.green(pixel) > Color.red(pixel) &&
            Color.green(pixel) > Color.blue(pixel)
    }

    private fun exactPixels(bitmap: Bitmap, color: Int): Int =
        countPixels(bitmap) { pixel -> pixel == color }

    private fun countPixels(bitmap: Bitmap, predicate: (Int) -> Boolean): Int {
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (predicate(bitmap.getPixel(x, y))) count++
            }
        }
        return count
    }

    /** The renderer + its measured size, built through the internal Kotlin classes. */
    private class Block(val renderer: Any, val width: Int, val height: Int)

    /** Reflection bridge to the Kotlin `internal` v3 classes. */
    private object Gate {
        private const val PREFIX = "io.github.kvmy666.duostatusbar.hook.v3."

        private val gateClass = Class.forName(PREFIX + "IosV3HostGate")
        private val gate = gateClass.getField("INSTANCE").get(null)
        private val blockViewClass = Class.forName(PREFIX + "IosBlockView")
        private val stateClass = Class.forName(PREFIX + "IosV3BlockState")
        private val metricsClass = Class.forName(PREFIX + "IosV3Metrics")
        private val configClass = Class.forName(PREFIX + "IosV3LayoutConfig")
        private val surfaceClass = Class.forName(PREFIX + "IosV3Surface")
        private val serviceClass = Class.forName(PREFIX + "IosV3Service")
        private val wifiStateClass = Class.forName(PREFIX + "IosV3WifiState")
        private val batteryClass = Class.forName(PREFIX + "IosV3Battery")
        private val simClass = Class.forName(PREFIX + "IosV3Sim")
        private val wifiClass = Class.forName(PREFIX + "IosV3Wifi")
        private val geometry = Class.forName(PREFIX + "IosBlockGeometry").getField("INSTANCE").get(null)

        private val markInstalled = gateClass.getMethod("markInstalledForTest")
        private val clear = gateClass.getMethod("clear")
        private val register = gateClass.getMethod(
            "register",
            View::class.java,
            blockViewClass,
            Integer.TYPE,
            Integer.TYPE,
            String::class.java
        )
        private val unregister = gateClass.getMethod("unregister", View::class.java)
        private val drawViaHook = gateClass.getMethod(
            "drawViaHook",
            View::class.java,
            Canvas::class.java
        )
        private val drawCalls = gateClass.getMethod("drawCalls", View::class.java)
        private val lastDrawSize = gateClass.getMethod("lastDrawSize", View::class.java)

        fun markInstalledForTest() = markInstalled.invoke(gate)

        fun clear() = clear.invoke(gate)

        fun register(view: View, renderer: Any, width: Int, height: Int, label: String): Boolean =
            register.invoke(gate, view, renderer, width, height, label) as Boolean

        fun unregister(view: View) = unregister.invoke(gate, view)

        fun drawViaHook(view: View, canvas: Canvas): Boolean =
            drawViaHook.invoke(gate, view, canvas) as Boolean

        fun drawCalls(view: View): Int = drawCalls.invoke(gate, view) as Int

        fun lastDrawSize(view: View): IntArray? = lastDrawSize.invoke(gate, view) as IntArray?

        fun newBlock(context: Context): Block {
            val state = newState()
            val config = configClass.getConstructor(
                java.lang.Boolean.TYPE,
                java.lang.Float.TYPE,
                java.util.Map::class.java
            ).newInstance(true, 1f, emptyMap<Any, Any>())
            val measure = geometry.javaClass.getMethod(
                "measure",
                stateClass,
                java.lang.Float.TYPE,
                java.lang.Float.TYPE,
                configClass,
                java.lang.Boolean.TYPE
            )
            val metrics = measure.invoke(geometry, state, 40f, 2f, config, false)
            val width = metrics.javaClass.getMethod("getDrawWidth").invoke(metrics) as Int
            val height = metrics.javaClass.getMethod("getDrawHeight").invoke(metrics) as Int
            val renderer = blockViewClass.getConstructor(Context::class.java)
                .newInstance(context)
            blockViewClass.getMethod(
                "setBlock",
                stateClass,
                metricsClass,
                Integer.TYPE,
                java.lang.Boolean.TYPE
            ).invoke(renderer, state, metrics, 20, false)
            return Block(renderer, width, height)
        }

        private fun newState(): Any {
            val surface = enumValue(surfaceClass, "HOME")
            val service = enumValue(serviceClass, "IN_SERVICE")
            val wifiState = enumValue(wifiStateClass, "VALIDATED")
            val battery = batteryClass.getConstructor(
                Integer.TYPE,
                java.lang.Boolean.TYPE,
                java.lang.Boolean.TYPE,
                java.lang.Boolean.TYPE,
                java.lang.Boolean.TYPE,
                Integer.TYPE
            ).newInstance(80, false, false, false, false, 3)
            val sim1 = simClass.getConstructor(
                Integer.TYPE,
                Integer.TYPE,
                Integer.TYPE,
                serviceClass,
                java.lang.Boolean.TYPE
            ).newInstance(1, 1, 3, service, true)
            val sim2 = simClass.getConstructor(
                Integer.TYPE,
                Integer.TYPE,
                Integer.TYPE,
                serviceClass,
                java.lang.Boolean.TYPE
            ).newInstance(2, 2, 2, service, false)
            val wifi = wifiClass.getConstructor(Integer.TYPE, wifiStateClass)
                .newInstance(3, wifiState)
            return stateClass.getConstructor(
                surfaceClass,
                batteryClass,
                java.util.List::class.java,
                wifiClass,
                String::class.java,
                java.lang.Boolean.TYPE,
                Integer.TYPE,
                java.lang.Long.TYPE
            ).newInstance(
                surface,
                battery,
                listOf(sim1, sim2),
                wifi,
                "5G",
                false,
                RENDER_GREEN,
                0L
            )
        }

        private fun enumValue(type: Class<*>, name: String): Any =
            type.enumConstants.orEmpty().first { (it as Enum<*>).name == name }
    }

    private companion object {
        const val STOCK_RED = 0xFFFF0000.toInt()
        const val RENDER_GREEN = 0xFF00FF00.toInt()
    }
}
