package io.github.kvmy666.duostatusbar.hook.diag

import android.view.View

/**
 * Pure formatting for the views a diagnostic line names. No I/O, no logging, no side effects: the caller
 * decides where the line goes.
 *
 * A token is deliberately narrow - a simple class name plus a resource entry name, or an identity hash
 * when there is no id. A report parser can then name the view that was measured without ever carrying a
 * package path, a view's text, a tag or a content description.
 */
object HostFacts {

    /** `-` for null; otherwise `SimpleName#idName`, falling back to `SimpleName#0x<hash>`. */
    fun viewToken(view: View?): String {
        if (view == null) return "-"
        val simple = view.javaClass.simpleName.ifEmpty { view.javaClass.name.substringAfterLast('.') }
        val idName = if (view.id != View.NO_ID) {
            try {
                view.resources.getResourceEntryName(view.id)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        return if (idName != null) {
            "$simple#$idName"
        } else {
            "$simple#0x" + Integer.toHexString(System.identityHashCode(view))
        }
    }

    /** `-` for null; otherwise the view's measured `WxH`. */
    fun sizeToken(view: View?): String = if (view == null) "-" else "${view.width}x${view.height}"

    /** The host-attach line: which surface, which host/row view and why. */
    fun hostLine(surface: String, state: String, host: View?, row: View?, reason: String): String =
        "duo host: stage=duo_host_$surface state=$state candidate=${viewToken(host)} " +
            "size=${sizeToken(host)} row=${viewToken(row)} reason=$reason"

    /**
     * The row line: the host, its pinned seat, the draw call count, the container view and the
     * measured age of the last host draw. [lastDrawAgeMs] is additive (`unknown` when unmeasured) so
     * the existing token contract is preserved.
     */
    fun rowLine(
        surface: String,
        host: View?,
        seatWidth: Int,
        seatHeight: Int,
        drawCalls: Int,
        container: View?,
        lastDrawAgeMs: Long? = null
    ): String =
        "duo row: surface=$surface host=${viewToken(host)} size=${sizeToken(host)} " +
            "seat=${seatWidth}x${seatHeight} draw=$drawCalls container=${viewToken(container)} " +
            "lastDrawAgeMs=${lastDrawAgeMs?.toString() ?: "unknown"}"

    /**
     * The size line: the slot geometry and who owns it. [inkW]x[inkH] is the ink that set the base and
     * [capSource] names where the cap came from (`root`, `row` or `none`); both are additive tokens
     * after `cap=` and before `owner=`.
     */
    fun sizeLine(
        side: Int,
        height: Int,
        base: Int,
        cap: Int,
        inkW: Int,
        inkH: Int,
        capSource: String,
        owner: String
    ): String =
        "duo size: stage=duo_size state=ready side=$side height=$height base=$base cap=$cap " +
            "ink=${inkW}x${inkH} capSource=$capSource owner=$owner"
}
