package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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

    /**
     * Removes only [slots] from the set this object added on [container], leaving any other tracked
     * slot for a later release. Used when one piece's proof fails so a sibling piece keeps its hide.
     */
    fun release(container: ViewGroup, slots: Collection<String>) {
        val wanted = slots.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return
        val dropped = synchronized(tracked) {
            val current = tracked[container] ?: return
            val mine = current.filter { it in wanted }
            val left = current.filterNot { it in wanted }.toMutableList()
            if (left.isEmpty()) tracked.remove(container) else tracked[container] = left
            mine
        }
        if (dropped.isNotEmpty() && remove(container, dropped)) runCatching { container.requestLayout() }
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
        val shape = shapeOf(container.javaClass)
        val addOne = shape.addOne
        if (addOne != null) {
            val added = ArrayList<String>(toAdd.size)
            for (slot in toAdd) {
                try {
                    addOne.invoke(container, slot)
                    added += slot
                } catch (_: Throwable) {
                    // Roll back what this call added. Anything the rollback could not prove removed
                    // stays in `addedSlots` so release() can retry it; `added` never holds a
                    // pre-existing slot, because toAdd already excludes them.
                    val removed = removeSlots(container, added)
                    val stuck = added.filterNot { it in removed }
                    return Result(false, stuck, "mutation_failed", "add_slot")
                }
            }
            return Result(true, added, "ignored_slots", "add_slot")
        }

        val addMany = shape.addMany
        if (addMany != null) {
            return try {
                addMany.invoke(container, ArrayList(toAdd))
                Result(true, toAdd, "ignored_slots", "add_slots")
            } catch (_: Throwable) {
                // The plural call may have added part of the list before it threw: return every
                // attempted slot so release() removes them.
                Result(false, toAdd, "mutation_failed", "add_slots")
            }
        }

        val setMany = shape.setMany
        if (setMany != null) {
            val union = LinkedHashSet<String>()
            existing?.let { union += it }
            union += toAdd
            return try {
                setMany.invoke(container, ArrayList(union))
                Result(true, toAdd, "ignored_slots", "set_slots")
            } catch (_: Throwable) {
                // The setter may have written part of the union: track the attempted slots for release.
                Result(false, toAdd, "mutation_failed", "set_slots")
            }
        }

        val collection = fieldCollection(container)
        if (collection is MutableCollection<*>) {
            return try {
                @Suppress("UNCHECKED_CAST")
                (collection as MutableCollection<Any?>).addAll(toAdd)
                Result(true, toAdd, "ignored_slots", "field")
            } catch (_: Throwable) {
                // addAll may have inserted some elements before throwing: track the attempted slots.
                Result(false, toAdd, "mutation_failed", "field")
            }
        }

        return Result(false, emptyList(), "container_without_ignored_slots", "view")
    }

    /**
     * Removes [added] through the first shape that works, returning the slots it actually removed so a
     * caller can keep a slot that could not be removed tracked for a retry.
     */
    private fun removeSlots(container: ViewGroup, added: List<String>): Set<String> {
        if (added.isEmpty()) return emptySet()
        val removed = LinkedHashSet<String>()
        val pending = ArrayList(added)
        val shape = shapeOf(container.javaClass)

        val removeOne = shape.removeOne
        if (removeOne != null) {
            val left = ArrayList<String>()
            for (slot in pending) {
                try {
                    removeOne.invoke(container, slot)
                    removed += slot
                } catch (_: Throwable) {
                    left += slot
                }
            }
            if (left.isEmpty()) return removed
            pending.clear()
            pending.addAll(left)
        }

        val removeMany = shape.removeMany
        if (removeMany != null) {
            try {
                removeMany.invoke(container, ArrayList(pending))
                removed += pending
                return removed
            } catch (_: Throwable) {
            }
        }

        val setMany = shape.setMany
        if (setMany != null) {
            val current = readIgnored(container)
            if (current != null) {
                try {
                    setMany.invoke(container, ArrayList(current - pending.toSet()))
                    removed += pending
                    return removed
                } catch (_: Throwable) {
                }
            }
        }

        val collection = fieldCollection(container)
        if (collection is MutableCollection<*>) {
            try {
                @Suppress("UNCHECKED_CAST")
                val mutable = collection as MutableCollection<Any?>
                for (slot in pending) if (mutable.remove(slot)) removed += slot
            } catch (_: Throwable) {
            }
        }
        return removed
    }

    private fun remove(container: ViewGroup, added: List<String>): Boolean =
        removeSlots(container, added).isNotEmpty()

    companion object {

        private const val WIFI = "wifi"
        private const val MOBILE = "mobile"
        private const val AIRPLANE = "airplane"
        private const val FIELD = "mIgnoredSlots"
        private const val FIELD_LEGACY = "ignoredSlots"

        /** A bounded row scan: a cyclic/absurd tree is undeterminable rather than a hang. */
        private const val ROW_SCAN_LIMIT = 64
        private const val ROW_LEAF_LIMIT = 512

        /**
         * The reflected API shape for one concrete view class, resolved once by walking the class
         * hierarchy. A null member is a cached negative too: a plain view with no `getSlot`, no
         * `mSlot`/`slot` field and no ignore-list API costs no reflection after its first call.
         */
        private class Shape(
            val getSlot: Method?,
            val mSlot: Field?,
            val slot: Field?,
            val ignoredField: Field?,
            val addOne: Method?,
            val removeOne: Method?,
            val addMany: Method?,
            val removeMany: Method?,
            val setMany: Method?
        ) {
            val supports: Boolean
                get() = ignoredField != null ||
                    addMany != null || setMany != null || removeMany != null ||
                    addOne != null || removeOne != null
        }

        /**
         * Class-keyed caches: a Class lives with its loader, not with a view, so no view is retained.
         * [fieldScans]/[methodScans] only move when a `declaredFields`/`declaredMethods` array is read.
         */
        private class DeclaredMembers(val fields: Array<Field>, val methods: Array<Method>)

        private val declared = ConcurrentHashMap<Class<*>, DeclaredMembers>()
        private val shapes = ConcurrentHashMap<Class<*>, Shape>()
        private val fieldScans = AtomicInteger()
        private val methodScans = AtomicInteger()

        private fun shapeOf(type: Class<*>): Shape =
            shapes.computeIfAbsent(type) { buildShape(it) }

        /** Each class's declared arrays are read at most once, ever (negative results included). */
        private fun declaredOf(type: Class<*>): DeclaredMembers =
            declared.computeIfAbsent(type) {
                val fields = try {
                    type.declaredFields
                } catch (_: Throwable) {
                    emptyArray()
                }
                fieldScans.incrementAndGet()
                val methods = try {
                    type.declaredMethods
                } catch (_: Throwable) {
                    emptyArray()
                }
                methodScans.incrementAndGet()
                DeclaredMembers(fields, methods)
            }

        /** One hierarchy walk per concrete class; every later lookup is a map hit. */
        private fun buildShape(type: Class<*>): Shape {
            val fields = ArrayList<Field>(8)
            val methods = ArrayList<Method>(16)
            var current: Class<*>? = type
            while (current != null) {
                val members = declaredOf(current)
                for (field in members.fields) fields.add(field)
                for (method in members.methods) methods.add(method)
                current = current.superclass
            }
            // FIELD wins over FIELD_LEGACY across the whole hierarchy, exactly as the old field() did.
            val ignored = (
                fields.firstOrNull { it.name == FIELD }
                    ?: fields.firstOrNull { it.name == FIELD_LEGACY }
                )?.accessible()
            return Shape(
                getSlot = findMethodIn(methods, "getSlot"),
                mSlot = fields.firstOrNull { it.name == "mSlot" }?.accessible(),
                slot = fields.firstOrNull { it.name == "slot" }?.accessible(),
                ignoredField = ignored,
                addOne = findMethodIn(methods, "addIgnoredSlot", String::class.java),
                removeOne = findMethodIn(methods, "removeIgnoredSlot", String::class.java),
                addMany = findCollectionMethodIn(methods, "addIgnoredSlots"),
                removeMany = findCollectionMethodIn(methods, "removeIgnoredSlots"),
                setMany = findCollectionMethodIn(methods, "setIgnoredSlots")
            )
        }

        private fun findMethodIn(methods: List<Method>, name: String, vararg params: Class<*>): Method? {
            for (method in methods) {
                if (method.name != name || method.parameterCount != params.size) continue
                if (!matches(method.parameterTypes, params)) continue
                return method.accessible()
            }
            return null
        }

        /** A `List`/`Collection`-parameter method (ColorOS/HyperOS name the same method either way). */
        private fun findCollectionMethodIn(methods: List<Method>, name: String): Method? =
            findMethodIn(methods, name, List::class.java)
                ?: findMethodIn(methods, name, Collection::class.java)

        private fun Field.accessible(): Field? = try {
            isAccessible = true
            this
        } catch (_: Throwable) {
            null
        }

        private fun Method.accessible(): Method? = try {
            isAccessible = true
            this
        } catch (_: Throwable) {
            null
        }

        /** The first field/method shape the measured families expose; used only to locate the owner. */
        fun supports(container: ViewGroup): Boolean = shapeOf(container.javaClass).supports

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
         * R31i: find the ignore-list container from the **row** itself, independent of visibility.
         *
         * A header row is often INVISIBLE or alpha 0 when the host is created, so the visible-only
         * router cannot see its Wi-Fi/mobile leaves. This walks the row's own subtree (hidden, INVISIBLE
         * and alpha-0 nodes included) for a supported container that carries a `wifi`/`mobile` leaf.
         * The container holding both is preferred; otherwise the nearest supported container (breadth
         * first from the row) is returned. Never the battery container and never airplane.
         */
        fun findRowContainer(row: ViewGroup): ViewGroup? {
            val pending = ArrayDeque<ViewGroup>()
            val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
            pending.add(row)
            var nearest: ViewGroup? = null
            var inspected = 0
            while (pending.isNotEmpty() && inspected < ROW_SCAN_LIMIT) {
                val group = pending.removeFirst()
                if (!seen.add(group)) continue
                inspected++
                if (supports(group)) {
                    if (nearest == null) nearest = group
                    val slots = slotSet(group)
                    if (slots.contains(WIFI) && slots.contains(MOBILE)) return group
                }
                for (index in 0 until group.childCount) {
                    val child = group.getChildAt(index)
                    if (child is ViewGroup) pending.add(child)
                }
            }
            return nearest
        }

        /** The `wifi`/`mobile` slots present anywhere under [container], regardless of visibility. */
        private fun slotSet(container: ViewGroup): Set<String> {
            val out = HashSet<String>(4)
            val pending = ArrayDeque<View>()
            val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
            pending.add(container)
            var inspected = 0
            while (pending.isNotEmpty() && inspected < ROW_LEAF_LIMIT) {
                val view = pending.removeLast()
                if (!seen.add(view)) continue
                inspected++
                val slot = readSlot(view)
                if (slot == WIFI || slot == MOBILE) out += slot
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) pending.add(view.getChildAt(index))
                }
            }
            return out
        }

        /**
         * `StatusBarIconView.getSlot()` / `ModernStatusBarView.getSlot()`, then the `mSlot`/`slot`
         * fields. Never a tag: the dump's slot is the container's own key, and a tag is not.
         */
        fun readSlot(view: View): String? {
            val shape = shapeOf(view.javaClass)
            val fromMethod = shape.getSlot?.let { method ->
                try {
                    (method.invoke(view) as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                } catch (_: Throwable) {
                    null
                }
            }
            if (fromMethod != null) return fromMethod
            fieldString(view, shape.mSlot)?.let { return it }
            return fieldString(view, shape.slot)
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

        private fun fieldString(view: View, field: Field?): String? {
            field ?: return null
            return try {
                (field.get(view) as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            }
        }

        private fun fieldCollection(container: ViewGroup): Collection<*>? {
            val field = shapeOf(container.javaClass).ignoredField ?: return null
            return try {
                field.get(container) as? Collection<*>
            } catch (_: Throwable) {
                null
            }
        }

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

        /** Test seam: clears the per-class shape/declared caches and resets both scan counters. */
        internal fun resetReflectionCacheForTest() {
            declared.clear()
            shapes.clear()
            fieldScans.set(0)
            methodScans.set(0)
        }

        /** Test seam: how many `declaredFields`/`declaredMethods` array reads have happened. */
        internal fun reflectionScanCountForTest(): Int = fieldScans.get() + methodScans.get()
    }
}
