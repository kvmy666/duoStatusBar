package io.github.kvmy666.duostatusbar.hook.diag

import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import io.github.kvmy666.duostatusbar.hook.StockIconKey
import io.github.kvmy666.duostatusbar.hook.StockIconKind

/** One stock icon found in the bounded inventory walk, with the live view it was read from. */
internal data class IosScannedSlot(val fact: IosSlotFact, val view: View)

/** The bounded result of one surface scan (logging-upgrade.md §3.2/§3.3/§3.12). */
internal data class IosScan(
    val surface: String,
    val slots: List<IosScannedSlot>,
    val total: Int,
    val truncated: Boolean,
    val compose: List<IosComposeFact>
)

/**
 * The read-only slot inventory behind `ios slot inventory`.
 *
 * It walks the same tree as [StockIconKey.inventory] (same ignore rules, same kind mapping, same
 * depth-first order and `#n` occurrence) but bounded to 16 emitted slots and depth 14, and it adds one
 * `data` row per mobile composite for its `mobile_type` descendant (R26-REV R3/D4 label evidence).
 * Nothing is hidden, sized or mutated; every reflection/read is guarded.
 */
internal object IosSlotInventory {

    private const val MAX_SLOTS = 16
    private const val MAX_DEPTH = 14
    private const val MAX_MOBILE_DEPTH = 8

    fun scan(surface: String, root: View?): IosScan = try {
        if (root == null) {
            IosScan(surface, emptyList(), 0, false, emptyList())
        } else {
            val entries = ArrayList<Entry>()
            val counts = HashMap<String, Int>()
            walk(root, depth = 0, isRoot = true, out = entries, counts = counts)

            val expanded = ArrayList<IosScannedSlot>(entries.size + 2)
            val compose = ArrayList<IosComposeFact>(2)
            for (entry in entries) {
                val fact = factOf(surface, entry)
                expanded.add(IosScannedSlot(fact, entry.view))
                if (fact.compose) compose.add(composeOf(fact, entry.view))
                if (fact.role == "mobile" || fact.compose) {
                    val leaf = findMobileType(entry.view, depth = 0)
                    if (leaf != null) {
                        expanded.add(IosScannedSlot(dataFactOf(surface, fact.occ, leaf), leaf))
                    }
                }
            }

            val total = expanded.size
            val shown = if (total > MAX_SLOTS) expanded.subList(0, MAX_SLOTS).toList() else expanded
            IosScan(
                surface = surface,
                slots = shown,
                total = total,
                truncated = total > MAX_SLOTS,
                compose = compose
            )
        }
    } catch (_: Throwable) {
        IosScan(surface, emptyList(), 0, false, emptyList())
    }

    /**
     * The slot name and how it was read: declared `mSlot` field, public `getSlot()`, `getSlotTag()`,
     * then the resource id / class fallbacks. The name is null whenever no slot API answered.
     */
    internal fun slotOf(view: View): Pair<String?, String> = try {
        val field = fieldSlot(view)
        if (!field.isNullOrBlank()) {
            field to "field"
        } else {
            val getSlot = reflectedString(view, "getSlot")
            if (!getSlot.isNullOrBlank()) {
                getSlot to "getSlot"
            } else {
                val tag = reflectedString(view, "getSlotTag")
                if (!tag.isNullOrBlank()) {
                    tag to "tag"
                } else if (idName(view) != null) {
                    null to "id"
                } else if (view.javaClass.simpleName.isNotBlank()) {
                    null to "class"
                } else {
                    null to "none"
                }
            }
        }
    } catch (_: Throwable) {
        null to "none"
    }

    private data class Entry(
        val view: View,
        val occurrence: Int,
        val kind: StockIconKind
    )

    private fun walk(
        view: View,
        depth: Int,
        isRoot: Boolean,
        out: MutableList<Entry>,
        counts: MutableMap<String, Int>
    ) {
        if (depth > MAX_DEPTH) return
        if (!isRoot) {
            if (ignored(view)) return
            val kind = kindOf(view)
            if (kind != StockIconKind.IGNORED) {
                val base = baseKey(view)
                val occurrence = (counts[base] ?: 0) + 1
                counts[base] = occurrence
                out.add(Entry(view, occurrence, kind))
                return
            }
            if (view !is ViewGroup) return
        }
        if (view !is ViewGroup) return
        val childCount = try {
            view.childCount
        } catch (_: Throwable) {
            0
        }
        for (index in 0 until childCount) {
            val child = try {
                view.getChildAt(index)
            } catch (_: Throwable) {
                null
            } ?: continue
            walk(child, depth + 1, isRoot = false, out = out, counts = counts)
        }
    }

    private fun factOf(surface: String, entry: Entry): IosSlotFact {
        val pair = slotOf(entry.view)
        val slot = pair.first?.takeIf { it.isNotBlank() } ?: "-"
        return IosSlotFact(
            surface = surface,
            slot = slot,
            role = roleOf(entry.kind),
            occ = entry.occurrence,
            view = className(entry.view),
            drawable = drawableName(entry.view),
            compose = isCompose(entry.view, entry.kind),
            boxW = widthOf(entry.view),
            boxH = heightOf(entry.view),
            vis = visibilityOf(entry.view),
            slotSrc = pair.second,
            cd = contentDescriptionOf(entry.view)
        )
    }

    private fun dataFactOf(surface: String, occurrence: Int, leaf: View): IosSlotFact = IosSlotFact(
        surface = surface,
        slot = "mobile_type",
        role = "data",
        occ = occurrence,
        view = className(leaf),
        drawable = drawableName(leaf),
        compose = false,
        boxW = widthOf(leaf),
        boxH = heightOf(leaf),
        vis = visibilityOf(leaf),
        slotSrc = "id",
        cd = contentDescriptionOf(leaf)
    )

    private fun composeOf(fact: IosSlotFact, view: View): IosComposeFact {
        val name = simpleName(view)
        val whole = name.contains("SingleBindableStatusBarComposeIconView") ||
            name.contains("StatusBarComposeIconView")
        return IosComposeFact(
            surface = fact.surface,
            host = fact.view,
            slot = fact.slot,
            whole = whole,
            view = fact.view
        )
    }

    internal fun roleOf(kind: StockIconKind): String = when (kind) {
        StockIconKind.BATTERY -> "battery"
        StockIconKind.WIFI -> "wifi"
        StockIconKind.CELLULAR, StockIconKind.COMBINED -> "mobile"
        // Airplane is its own role, not "other": it is requested/hidden only when the renderer owns it.
        StockIconKind.AIRPLANE -> "airplane"
        StockIconKind.COMPOSE, StockIconKind.OTHER, StockIconKind.IGNORED -> "other"
    }

    private fun isCompose(view: View, kind: StockIconKind): Boolean {
        val name = simpleName(view)
        return kind == StockIconKind.COMPOSE ||
            name.contains("ComposeView") ||
            name.contains("StatusBarComposeIconView")
    }

    private fun findMobileType(view: View, depth: Int): View? {
        if (depth > MAX_MOBILE_DEPTH) return null
        if (view !is ViewGroup) return null
        val childCount = try {
            view.childCount
        } catch (_: Throwable) {
            0
        }
        for (index in 0 until childCount) {
            val child = try {
                view.getChildAt(index)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (isMobileType(child)) return child
            val nested = findMobileType(child, depth + 1)
            if (nested != null) return nested
        }
        return null
    }

    private fun isMobileType(view: View): Boolean = try {
        idName(view) == "mobile_type" || view.javaClass.simpleName.contains("mobile_type")
    } catch (_: Throwable) {
        false
    }

    private fun fieldSlot(view: View): String? {
        var cls: Class<*>? = view.javaClass
        var guard = 0
        while (cls != null && guard < 8) {
            try {
                val field = cls.getDeclaredField("mSlot")
                field.isAccessible = true
                return field.get(view) as? String
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
                guard++
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun reflectedString(view: View, method: String): String? = try {
        view.javaClass.getMethod(method).invoke(view) as? String
    } catch (_: Throwable) {
        null
    }

    private fun baseKey(view: View): String = try {
        StockIconKey.baseKey(view)
    } catch (_: Throwable) {
        "class:" + className(view)
    }

    private fun ignored(view: View): Boolean = try {
        StockIconKey.isIgnored(view)
    } catch (_: Throwable) {
        true
    }

    private fun kindOf(view: View): StockIconKind = try {
        StockIconKey.kindOf(view)
    } catch (_: Throwable) {
        StockIconKind.IGNORED
    }

    private fun idName(view: View): String? {
        val id = try {
            view.id
        } catch (_: Throwable) {
            View.NO_ID
        }
        if (id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            null
        }
    }

    private fun simpleName(view: View): String = try {
        view.javaClass.simpleName
    } catch (_: Throwable) {
        ""
    }

    private fun className(view: View): String = IosSanitize.className(simpleName(view))

    /**
     * The drawable's own class name, unwrapping `DrawableWrapper` (a vendor `ScalingDrawableWrapper`
     * around our glyph is common on Samsung). The strict verdict's visible check keys on the inner
     * `Ios*Drawable` name, so the wrapper must not hide it. Bounded to 4 levels.
     */
    internal fun drawableName(view: View): String = try {
        if (view is ImageView) {
            var drawable: Drawable? = view.drawable
            var guard = 0
            while (drawable is DrawableWrapper && guard < 4) {
                drawable = drawable.drawable
                guard++
            }
            IosSanitize.className(drawable?.javaClass?.simpleName)
        } else {
            "none"
        }
    } catch (_: Throwable) {
        "none"
    }

    private fun widthOf(view: View): Int = try {
        view.width
    } catch (_: Throwable) {
        0
    }

    private fun heightOf(view: View): Int = try {
        view.height
    } catch (_: Throwable) {
        0
    }

    private fun visibilityOf(view: View): Int = try {
        view.visibility
    } catch (_: Throwable) {
        View.VISIBLE
    }

    private fun contentDescriptionOf(view: View): String = try {
        IosSanitize.contentDescription(view.contentDescription)
    } catch (_: Throwable) {
        "none"
    }
}

/**
 * The once-per-process scan store. A surface is replaced when it is re-scanned (D14: a re-inflate
 * should update the inventory), and [all] keeps insertion order so the dump is stable.
 */
internal object IosDiagState {

    private val scans = LinkedHashMap<String, IosScan>()

    @Synchronized
    fun put(scan: IosScan) {
        try {
            scans[scan.surface] = scan
        } catch (_: Throwable) {
            // A store that cannot hold the scan must still not throw inside System UI.
        }
    }

    @Synchronized
    fun get(surface: String): IosScan? = try {
        scans[surface]
    } catch (_: Throwable) {
        null
    }

    @Synchronized
    fun all(): List<IosScan> = try {
        scans.values.toList()
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * Drops [surface]'s scan. A surface that was detached/re-inflated must not keep its old views
     * alive through this store (R26-REV D14): the next generation re-scans and re-records.
     */
    @Synchronized
    fun remove(surface: String) {
        try {
            scans.remove(surface)
        } catch (_: Throwable) {
            // A store that cannot drop an entry must still not throw inside System UI.
        }
    }

    @Synchronized
    fun resetForTest() {
        try {
            scans.clear()
        } catch (_: Throwable) {
            // Nothing to clear.
        }
    }
}
