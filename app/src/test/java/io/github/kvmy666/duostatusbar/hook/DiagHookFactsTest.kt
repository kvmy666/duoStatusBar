package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R37 B7: the bounded hook summary is supplied by the caller and printed inside `module:`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagHookFactsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the hook facts line is printed inside module after the stage line`() {
        val dump = Diag.collect(
            context = context,
            root = null,
            stage = 1,
            settings = null,
            element = null,
            hookFacts = listOf("hooks: boot=attempted panel=installed hostGate=installed v3=inactive")
        )
        assertTrue(
            "the dump must carry the bounded hook summary:\n$dump",
            dump.contains("  hooks: boot=attempted panel=installed hostGate=installed v3=inactive")
        )
        assertTrue(
            dump,
            dump.indexOf("  hooks:") > dump.indexOf("  stage=")
        )
    }
}
