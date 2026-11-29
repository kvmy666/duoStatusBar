package io.github.kvmy666.duostatusbar.hook

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup

/**
 * Builds [BoxProof] facts from a live view. All Android reads are here; the model and its report stay
 * pure. Nothing is vendor/class/device specific: the chain is whatever the host's tree is.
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
        val location = IntArray(2)
        try {
            view.getLocationInWindow(location)
        } catch (_: Throwable) {
            location[0] = view.left
            location[1] = view.top
        }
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
        val windowVisible = try {
            root?.isShown == true
        } catch (_: Throwable) {
            false
        }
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
            viewRect = viewRect,
            windowRect = Bounds(0, 0, windowWidth, windowHeight),
            globalVisibleRect = globalRect
        )
        val failure = BoxProof.evaluate(facts)
        return BoxProofResult(
            surface = surface,
            failure = failure,
            facts = facts,
            viewRect = viewRect,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            culprit = BoxProof.firstCulprit(failure, chain),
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
        val location = IntArray(2)
        try {
            view.getLocationInWindow(location)
        } catch (_: Throwable) {
            location[0] = view.left
            location[1] = view.top
        }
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
            )
        )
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
