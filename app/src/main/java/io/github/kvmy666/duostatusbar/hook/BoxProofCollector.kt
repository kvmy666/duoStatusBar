package io.github.kvmy666.duostatusbar.hook

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * Builds [BoxProof] facts from a live view. All Android reads are here; the model and its report stay
 * pure. Nothing is vendor/class/device specific: the chain is whatever the host's tree is.
 *
 * Coordinates are screen coordinates throughout: the view rect, every chain node and the window rect
 * all come from `getLocationOnScreen`. The proof's clipping test walks those chain bounds (and padding
 * content bounds); `getGlobalVisibleRect` is retained only for the diagnostic line because it is
 * fragile and can differ on a perfectly visible view.
 */
internal object BoxProofCollector {

    fun prove(view: View, expectedParent: View?, surface: String): BoxProofResult =
        prove(view, expectedParent != null && view.parent === expectedParent, surface)

    fun prove(view: View, parentOk: Boolean, surface: String): BoxProofResult {
        val chain = chain(view)
        val self = chain.firstOrNull()
        val ancestors = chain.drop(1)
        val root = rootOf(view)
        val windowWidth = root?.width ?: 0
        val windowHeight = root?.height ?: 0
        val rootLocation = root?.let { locationOnScreen(it) }
        val windowRect = if (rootLocation != null) {
            Bounds(
                rootLocation[0],
                rootLocation[1],
                rootLocation[0] + windowWidth,
                rootLocation[1] + windowHeight
            )
        } else {
            Bounds(0, 0, 0, 0)
        }
        val location = locationOnScreen(view)
        val viewRect = Bounds(
            location[0],
            location[1],
            location[0] + view.width,
            location[1] + view.height
        )
        val global = Rect()
        val globalOk = try {
            view.getGlobalVisibleRect(global)
        } catch (_: Throwable) {
            false
        }
        val globalRect = if (globalOk) {
            Bounds(global.left, global.top, global.right, global.bottom)
        } else {
            Bounds(0, 0, 0, 0)
        }
        val drawnRect = BoxProof.drawnContent(viewRect)
        val windowSized = root != null && windowWidth > 0 && windowHeight > 0 &&
            windowWidth >= drawnRect.width && windowHeight >= drawnRect.height
        val windowVisible = try {
            root?.isShown == true
        } catch (_: Throwable) {
            false
        }
        val clipped = BoxProof.clipCulprit(chain, drawnRect) != null
        val facts = BoxFacts(
            attached = try {
                view.isAttachedToWindow
            } catch (_: Throwable) {
                false
            },
            parentOk = parentOk,
            selfVisible = self?.visibility == BOX_VISIBLE,
            ancestorVisible = ancestors.all { it.visibility == BOX_VISIBLE },
            ancestorInvisible = ancestors.any { it.visibility == BOX_INVISIBLE },
            ancestorGone = ancestors.any { it.visibility == BOX_GONE },
            alpha = chain.minOfOrNull { it.alpha } ?: 1f,
            width = view.width,
            height = view.height,
            windowVisible = windowVisible,
            windowSized = windowSized,
            viewRect = viewRect,
            windowRect = windowRect,
            globalVisibleRect = globalRect,
            clipped = clipped,
            drawnRect = drawnRect
        )
        val failure = BoxProof.evaluate(facts, surface)
        return BoxProofResult(
            surface = surface,
            failure = failure,
            facts = facts,
            viewRect = viewRect,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            culprit = BoxProof.firstCulprit(failure, chain, drawnRect),
            chain = chain
        )
    }

    /** Self first, then every ancestor up to and including the root view. */
    private fun chain(view: View): List<BoxNode> {
        val out = ArrayList<BoxNode>(8)
        val root = rootOf(view)
        var current: View? = view
        while (current != null) {
            out += node(current)
            if (current === root) break
            current = current.parent as? View
        }
        return out
    }

    private fun node(view: View): BoxNode {
        val location = locationOnScreen(view)
        return BoxNode(
            className = view.javaClass.simpleName,
            idName = idName(view),
            left = view.left,
            translationX = view.translationX,
            clipChildren = (view as? ViewGroup)?.clipChildren ?: false,
            visibility = view.visibility,
            alpha = view.alpha,
            bounds = Bounds(
                location[0],
                location[1],
                location[0] + view.width,
                location[1] + view.height
            ),
            measuredWidth = view.measuredWidth,
            measuredHeight = view.measuredHeight,
            lpWidth = view.layoutParams?.width ?: 0,
            lpHeight = view.layoutParams?.height ?: 0,
            weight = (view.layoutParams as? LinearLayout.LayoutParams)?.weight ?: 0f,
            clipToPadding = (view as? ViewGroup)?.clipToPadding ?: false,
            paddingLeft = (view as? ViewGroup)?.paddingLeft ?: 0,
            paddingRight = (view as? ViewGroup)?.paddingRight ?: 0,
            paddingTop = (view as? ViewGroup)?.paddingTop ?: 0,
            paddingBottom = (view as? ViewGroup)?.paddingBottom ?: 0,
            contentBounds = contentBounds(view, location[0], location[1])
        )
    }

    /** Screen bounds inset by padding, clamped to an empty rect when padding exceeds the size. */
    private fun contentBounds(view: View, screenLeft: Int, screenTop: Int): Bounds {
        val group = view as? ViewGroup ?: return Bounds(
            screenLeft,
            screenTop,
            screenLeft + view.width,
            screenTop + view.height
        )
        val left = (screenLeft + group.paddingLeft).coerceAtMost(screenLeft + view.width)
        val top = (screenTop + group.paddingTop).coerceAtMost(screenTop + view.height)
        val right = (screenLeft + view.width - group.paddingRight).coerceAtLeast(left)
        val bottom = (screenTop + view.height - group.paddingBottom).coerceAtLeast(top)
        return Bounds(left, top, right, bottom)
    }

    private fun locationOnScreen(view: View): IntArray {
        val location = IntArray(2)
        try {
            view.getLocationOnScreen(location)
        } catch (_: Throwable) {
            location[0] = view.left
            location[1] = view.top
        }
        return location
    }

    private fun rootOf(view: View): View? = try {
        view.rootView
    } catch (_: Throwable) {
        null
    }

    private fun idName(view: View): String = try {
        val id = view.id
        if (id == View.NO_ID) "none" else view.resources.getResourceName(id)
    } catch (_: Throwable) {
        if (view.id == View.NO_ID) "none" else "0x" + Integer.toHexString(view.id)
    }
}
