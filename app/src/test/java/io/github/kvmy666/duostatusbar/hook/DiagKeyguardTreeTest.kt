package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R37: the keyguard status-bar tree is dumped as its own bounded section; no root omits it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagKeyguardTreeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `a keyguard root renders its own section with class id and size`() {
        val root = FrameLayout(context)
        root.addView(View(context), FrameLayout.LayoutParams(10, 20))
        root.layout(0, 0, 100, 50)

        val text = Diag.keyguardTreeText(root)

        assertTrue(text, text.startsWith("view tree (keyguard status bar):"))
        assertTrue(text, text.contains("FrameLayout"))
        assertTrue(text, text.contains("id="))
        assertTrue(text, text.contains("100x50"))
    }

    @Test
    fun `a null keyguard root omits the section`() {
        assertEquals("", Diag.keyguardTreeText(null))
    }
}
