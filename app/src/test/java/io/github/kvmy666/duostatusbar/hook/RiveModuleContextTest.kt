package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Blocker 1: inside SystemUI the module package's `Application` is never created, so
 * `createPackageContext(MODULE_PACKAGE, 0).getApplicationContext()` is null and the Rive builder
 * dereferenced it (`getApplicationContext(...) must not be null`). Evidence:
 * `.pm/evidence/r25-merge/B/00-late-enable/late-after/logcat-DuoSB.txt:53`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RiveModuleContextTest {

    @Test
    fun `application context is the wrapper itself and never null`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val wrapped = ModuleContext(base)

        assertNotNull("the builder dereferences it", wrapped.applicationContext)
        assertSame("a distinct non-null context would break Rive's ownership", wrapped, wrapped.applicationContext)
    }

    @Test
    fun `resources and assets still resolve through the wrapped package context`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val wrapped = ModuleContext(base)

        assertSame(base.resources, wrapped.resources)
        assertSame(base.assets, wrapped.assets)
        assertTrue(wrapped.assets.list("")?.isNotEmpty() == true)
    }

    @Test
    fun `the builder is given the wrapped module context and not the host context`() {
        val code = riveViewCode()
        assertTrue(
            "the builder must still build from moduleContext() (B/00-late-enable logcat:53)",
            code.contains("val module = moduleContext()")
        )
        assertTrue(
            "moduleContext must wrap the package context in a ContextWrapper",
            code.contains("ModuleContext(context.createPackageContext(MODULE_PACKAGE, 0))")
        )
        assertTrue(
            "the wrapper must return itself so getApplicationContext cannot be null",
            code.contains("override fun getApplicationContext(): Context = this")
        )
    }

    /** Reads DuoRiveView.kt with line comments stripped, so a comment cannot pass the check. */
    private fun riveViewCode(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoRiveView.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoRiveView.kt not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }
}
