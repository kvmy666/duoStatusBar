package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R3 process-level guarantees for the offscreen renderer: one shared breaker guard (C3/M14 counts once
 * per process, not once per sink) and no `TextureView`/injected Rive view on the bar path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoRiveStateTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        DuoRiveState.resetForTest()
    }

    @After
    fun tearDown() {
        DuoRiveState.resetForTest()
    }

    @Test
    fun `the process shares one guard across sink recreations`() {
        val first = DuoRiveState.guard(context)
        val second = DuoRiveState.guard(context)
        assertSame("a recreated sink must reuse the process guard", first, second)

        DuoRiveState.resetForTest()
        val third = DuoRiveState.guard(context)
        assertNotSame("the test reset drops the cached guard", first, third)
    }

    @Test
    fun `the bar path never references a TextureView or the injected Rive view`() {
        for (name in listOf("DuoRiveOffscreen.kt", "DuoRiveRing.kt", "DuoRuntime.kt")) {
            val code = stripComments(source(name))
            assertFalse("$name must not reference TextureView", code.contains("TextureView"))
            assertFalse("$name must not reference DuoRiveView", code.contains("DuoRiveView"))
        }
    }

    private fun source(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    /** A comment that mentions a forbidden class is not a reference; strip both comment forms. */
    private fun stripComments(text: String): String =
        text.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("//[^\\n]*"), "")
}
