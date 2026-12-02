package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * R30 fix 1: hide inside the system icon container through its own ignore list.
 *
 * Evidence: oos16 `StatusIconContainer.onMeasure` L278 filters
 * `!mIgnoredSlots.contains(statusIconDisplayable.getSlot())` and `updateStates` L415-416 forces an
 * ignored slot to `visibleState=2`, so a `View.GONE` child still reserves width. The phone dump shows
 * the home `statusIcons` at 190 px vs the keyguard 108 px
 * (`/home/abdulkarim/duoStatusBar/.pm/evidence/phone-v3b/sysui-dump.txt:37322/36056/37340`).
 *
 * The API shape is read, never assumed:
 * - oos15/16, Pixel A15/A16, One UI 7/8.5: `ArrayList mIgnoredSlots` +
 *   `addIgnoredSlot(String)` + `removeIgnoredSlot(String)` (some also have the plural);
 * - ColorOS15, realmeUI6, Flyme: the same list with plural add/remove;
 * - ColorOS17: `Set mIgnoredSlots` + plural add/remove;
 * - AOSP17: `Set mIgnoredSlots` field only, `removeIgnoredSlot(String)`, no add;
 * - HyperOS2: `MiuiStatusIconContainer` with `mIgnoredSlots` + `setIgnoredSlots(List)` only;
 * - HyperOS3/4: the field is named `ignoredSlots`.
 *
 * Only Wi-Fi and mobile are ever added; airplane is the system's own icon and is refused. The tracker is
 * identity-scoped (weak keys) and remembers only the slots this object added, so a pre-existing vendor
 * slot is never removed on teardown. UI-thread only: all mutation and reflection happen on the caller.
 */
internal class IosV3IgnoredSlots {

    /** [addedSlots] is exactly what this call added; pre-existing slots are never claimed. */
    data class Result(
        val applied: Boolean,
        val addedSlots: List<String>,
        val reason: String,
        val route: String
    )

    private val logOnce = LogOnce()

    /** Weak identity map: a re-created container never inherits another container's slots. */
    private val tracked: MutableMap<ViewGroup, MutableList<String>> =
        Collections.synchronizedMap(WeakHashMap<ViewGroup, MutableList<String>>())

    /**
     * Adds the requested `wifi`/`mobile` slots to [container]'s own ignore list.
     *
     * Preference order is the measured API ladder: `addIgnoredSlot(String)` per slot, then
     * `addIgnoredSlots(List)`, then `setIgnoredSlots(union(existing, wanted))`, then the public field
     * (`mIgnoredSlots` then `ignoredSlots`) when it is a mutable `Collection`/`Set`/`List`. A container
     * with none of these is reported as `container_without_ignored_slots` and the caller keeps the view
     * route.
     */
    fun apply(container: ViewGroup, slots: Collection<String>): Result {
        val requested = slots.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        val askedAirplane = requested.contains(AIRPLANE)
        if (askedAirplane) {
            logOnce.once("ignored_slots.airplane_refused") {
                L.i("v3 hide: route=view state=failed reason=airplane_refused slots=airplane")
            }
        }
        val wanted = requested.filter { it == WIFI || it == MOBILE }.distinct()
        if (wanted.isEmpty()) {
            return Result(
                applied = false,
                addedSlots = emptyList(),
                reason = if (askedAirplane) "airplane_refused" else "no_slots",
                route = "view"
            )
        }

        // R30 fix 2: when the current list cannot be read, every mutation shape (per-slot add, plural
        // add, setter union, field) would either drop the vendor's slots or claim ones we did not add.
        // Keep the view route instead of guessing; a container with no ignore-list API at all keeps its
        // existing `container_without_ignored_slots` token.
        val existing = readIgnored(container)
            ?: return Result(
                applied = false,
                addedSlots = emptyList(),
                reason = if (supports(container)) {
                    "unknown_existing"
                } else {
                    "container_without_ignored_slots"
                },
                route = "view"
            )
        val toAdd = wanted.filterNot { it in existing }
        if (toAdd.isEmpty()) {
            // The container already ignores them; nothing new to claim and nothing to add.
            return Result(true, emptyList(), "already_ignored", "existing")
        }

        val mutation = add(container, toAdd, existing)
        if (mutation.addedSlots.isNotEmpty()) {
            synchronized(tracked) {
                val current = tracked[container]?.toMutableList() ?: mutableListOf()
                for (slot in mutation.addedSlots) if (slot !in current) current += slot
                tracked[container] = current
            }
        }
        if (!mutation.applied) return mutation
        runCatching { container.requestLayout() }
        return mutation
    }

    /**
     * Removes exactly the slots [apply] added. Idempotent and identity-safe: a second call, or a call
     * after the container was replaced, is a no-op. The container is asked to lay out again only when
     * something actually changed.
     */
    fun release(container: ViewGroup) {
        val added = synchronized(tracked) { tracked.remove(container) } ?: return
        if (added.isEmpty()) return
        if (remove(container, added)) runCatching { container.requestLayout() }
    }

    /** Releases every tracked container; used by the engine on stop/detach. */
    fun releaseAll() {
        val containers = synchronized(tracked) { tracked.keys.toList() }
        for (container in containers) release(container)
    }

    private fun add(
        container: ViewGroup,
        toAdd: List<String>,
        existing: Set<String>?
    ): Result {
        val addOne = findMethod(container, "addIgnoredSlot", String::class.java)
        if (addOne != null) {
            val added = ArrayList<String>(toAdd.size)
            for (slot in toAdd) {
                try {
                    addOne.invoke(container, slot)
                    added += slot
                } catch (_: Throwable) {
                    // Roll back the slots this call already added so nothing is left behind or tracked.
                    runCatching { remove(container, added) }
                    return Result(false, emptyList(), "mutation_failed", "add_slot")
                }
            }
            return Result(true, added, "ignored_slots", "add_slot")
        }

        val addMany = findCollectionMethod(container, "addIgnoredSlots")
        if (addMany != null) {
            return try {
                addMany.invoke(container, ArrayList(toAdd))
                Result(true, toAdd, "ignored_slots", "add_slots")
            } catch (_: Throwable) {
                Result(false, emptyList(), "mutation_failed", "add_slots")
            }
        }

        val setMany = findCollectionMethod(container, "setIgnoredSlots")
        if (setMany != null) {
            val union = LinkedHashSet<String>()
            existing?.let { union += it }
            union += toAdd
            return try {
                setMany.invoke(container, ArrayList(union))
                Result(true, toAdd, "ignored_slots", "set_slots")
            } catch (_: Throwable) {
                Result(false, emptyList(), "mutation_failed", "set_slots")
            }
        }

        val collection = fieldCollection(container)
        if (collection is MutableCollection<*>) {
            return try {
                @Suppress("UNCHECKED_CAST")
                (collection as MutableCollection<Any?>).addAll(toAdd)
                Result(true, toAdd, "ignored_slots", "field")
            } catch (_: Throwable) {
                Result(false, emptyList(), "mutation_failed", "field")
            }
        }

        return Result(false, emptyList(), "container_without_ignored_slots", "view")
    }

    private fun remove(container: ViewGroup, added: List<String>): Boolean {
        val removeOne = findMethod(container, "removeIgnoredSlot", String::class.java)
        if (removeOne != null) {
            var all = true
            for (slot in added) {
                try {
                    removeOne.invoke(container, slot)
                } catch (_: Throwable) {
                    all = false
                }
            }
            if (all) return true
        }

        val removeMany = findCollectionMethod(container, "removeIgnoredSlots")
        if (removeMany != null) {
            try {
                removeMany.invoke(container, ArrayList(added))
                return true
            } catch (_: Throwable) {
            }
        }

        val setMany = findCollectionMethod(container, "setIgnoredSlots")
        if (setMany != null) {
            val current = readIgnored(container)
            if (current != null) {
                try {
                    setMany.invoke(container, ArrayList(current - added.toSet()))
                    return true
                } catch (_: Throwable) {
                }
            }
        }

        val collection = fieldCollection(container)
        if (collection is MutableCollection<*>) {
            try {
                @Suppress("UNCHECKED_CAST")
                (collection as MutableCollection<Any?>).removeAll(added)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    companion object {

        private const val WIFI = "wifi"
        private const val MOBILE = "mobile"
        private const val AIRPLANE = "airplane"
        private const val FIELD = "mIgnoredSlots"
        private const val FIELD_LEGACY = "ignoredSlots"

        /** The first field/method shape the measured families expose; used only to locate the owner. */
        fun supports(container: ViewGroup): Boolean =
            field(container, FIELD) != null ||
                field(container, FIELD_LEGACY) != null ||
                findCollectionMethod(container, "addIgnoredSlots") != null ||
                findCollectionMethod(container, "setIgnoredSlots") != null ||
                findCollectionMethod(container, "removeIgnoredSlots") != null ||
                findMethod(container, "addIgnoredSlot", String::class.java) != null ||
                findMethod(container, "removeIgnoredSlot", String::class.java) != null

        /**
         * The nearest ancestor of [node] that owns an ignore list. [node] itself is a leaf and is never
         * considered; a plain `LinearLayout`/vivo `BlockableLinearLayout` returns null and keeps the
         * view route.
         */
        fun findSupportedContainer(node: View): ViewGroup? {
            var parent = node.parent
            while (parent is ViewGroup) {
                if (supports(parent)) return parent
                parent = parent.parent
            }
            return null
        }

        /**
         * `StatusBarIconView.getSlot()` / `ModernStatusBarView.getSlot()`, then the `mSlot`/`slot`
         * fields. Never a tag: the dump's slot is the container's own key, and a tag is not.
         */
        fun readSlot(view: View): String? {
            callSlot(view)?.let { return it }
            fieldString(view, "mSlot")?.let { return it }
            return fieldString(view, "slot")
        }

        /** The container's own current ignore list, or null when it cannot be read. */
        fun readIgnored(container: ViewGroup): Set<String>? {
            val collection = fieldCollection(container) ?: return null
            val out = LinkedHashSet<String>()
            for (value in collection) {
                if (value is String && value.isNotBlank()) out += value.trim().lowercase()
            }
            return out
        }

        private fun callSlot(view: View): String? {
            val method = findMethod(view, "getSlot")
                ?: findDeclaredMethod(view, "getSlot")
                ?: return null
            return try {
                (method.invoke(view) as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            }
        }

        private fun fieldString(view: View, name: String): String? {
            val field = field(view, name) ?: return null
            return try {
                (field.get(view) as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            }
        }

        private fun fieldCollection(container: ViewGroup): Collection<*>? {
            val field = field(container, FIELD) ?: field(container, FIELD_LEGACY) ?: return null
            return try {
                field.get(container) as? Collection<*>
            } catch (_: Throwable) {
                null
            }
        }

        private fun field(type: Any, name: String): Field? {
            var current: Class<*>? = type.javaClass
            while (current != null) {
                val found = try {
                    current.getDeclaredField(name)
                } catch (_: Throwable) {
                    null
                }
                if (found != null) {
                    return try {
                        found.isAccessible = true
                        found
                    } catch (_: Throwable) {
                        null
                    }
                }
                current = current.superclass
            }
            return null
        }

        /** A `List`/`Collection`-parameter method (ColorOS/HyperOS name the same method either way). */
        private fun findCollectionMethod(type: Any, name: String): Method? =
            findMethod(type, name, List::class.java)
                ?: findMethod(type, name, Collection::class.java)

        private fun findMethod(type: Any, name: String, vararg params: Class<*>): Method? {
            var current: Class<*>? = type.javaClass
            while (current != null) {
                for (method in runCatching { current.declaredMethods }.getOrDefault(emptyArray())) {
                    if (method.name != name || method.parameterCount != params.size) continue
                    if (!matches(method.parameterTypes, params)) continue
                    return try {
                        method.isAccessible = true
                        method
                    } catch (_: Throwable) {
                        null
                    }
                }
                current = current.superclass
            }
            return null
        }

        private fun findDeclaredMethod(type: Any, name: String): Method? =
            findMethod(type, name)

        private fun matches(actual: Array<Class<*>>, expected: Array<out Class<*>>): Boolean {
            for (index in expected.indices) {
                if (!actual[index].isAssignableFrom(expected[index]) &&
                    !expected[index].isAssignableFrom(actual[index])
                ) {
                    return false
                }
            }
            return true
        }
    }
}
