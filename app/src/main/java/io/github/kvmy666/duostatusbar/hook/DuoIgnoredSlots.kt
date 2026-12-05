package io.github.kvmy666.duostatusbar.hook

import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One hidden stock slot as the hider observed it, kept for the gated `ios hide` diagnostic section.
 *
 * [surface] is the route that owns the row (`home`, `keyguard`, `shade`, `qs`); [slot] is the stable
 * stock key ([StockIconKey.baseKey]); [mode] is `gone` or `invisible`. [reasserts] counts vendor
 * re-shows this pass had to undo, and [culprit] names the last re-shown view.
 */
internal data class HideSlotFact(
    val surface: String,
    val slot: String,
    val mode: String,
    val applied: Boolean,
    val reasserts: Int,
    val culprit: String,
    val atMs: Long
)

/**
 * R-HIDE (design §11): the Duo-side container ignore-list applier, extended from the v3 wifi/mobile
 * route to every `slot:` the user selected.
 *
 * `IosV3IgnoredSlots` is shared with iOS and deliberately accepts only `wifi`/`mobile`; Duo must not
 * change that file. This class repeats the **same** measured mutation ladder for the Duo rows:
 * `addIgnoredSlot(String)` per slot, then `addIgnoredSlots(List)`, then `setIgnoredSlots(union)`, then a
 * mutable `mIgnoredSlots`/`ignoredSlots` field. Any requested `slot:` is accepted except `airplane`,
 * which stays the system's own icon.
 *
 * The tracker is a weak identity map of exactly what this object added, so a pre-existing vendor slot
 * is never claimed and a re-created container never inherits another container's slots. Per-class
 * reflection shapes are cached, negative results included; the hot path is a map hit. No vendor
 * literal is used: the names below are the measured generic API shapes.
 */
internal class DuoIgnoredSlots {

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
     * Adds [slots] to [container]'s own ignore list. [slots] may be any container slot name; airplane
     * is refused and pre-existing slots are left untouched. Returns exactly what was added so
     * [release] can undo it.
     */
    fun apply(container: ViewGroup, slots: Collection<String>): Result {
        val requested = slots.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        val askedAirplane = requested.contains(AIRPLANE)
        if (askedAirplane) {
            logOnce.once("duo_ignored_slots.airplane_refused") {
                L.i("duo hide: route=view state=failed reason=airplane_refused slots=airplane")
            }
        }
        val wanted = requested.filterNot { it == AIRPLANE }.distinct()
        if (wanted.isEmpty()) {
            return Result(
                applied = false,
                addedSlots = emptyList(),
                reason = if (askedAirplane) "airplane_refused" else "no_slots",
                route = "view"
            )
        }

        // When the list cannot be read, every mutation shape would either drop the vendor's slots or
        // claim slots we did not add. Keep the view route instead of guessing.
        val existing = readIgnored(container)
            ?: return Result(
                applied = false,
                addedSlots = emptyList(),
                reason = if (supports(container)) "unknown_existing" else "container_without_ignored_slots",
                route = "view"
            )
        val toAdd = wanted.filterNot { it in existing }
        if (toAdd.isEmpty()) return Result(true, emptyList(), "already_ignored", "existing")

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

    /** Removes exactly the slots [apply] added; idempotent and identity-safe. */
    fun release(container: ViewGroup) {
        val added = synchronized(tracked) { tracked.remove(container) } ?: return
        if (added.isEmpty()) return
        if (removeSlots(container, added).isNotEmpty()) runCatching { container.requestLayout() }
    }

    /** Releases every tracked container; used on stop/detach. */
    fun releaseAll() {
        val containers = synchronized(tracked) { tracked.keys.toList() }
        for (container in containers) release(container)
    }

    private fun add(container: ViewGroup, toAdd: List<String>, existing: Set<String>?): Result {
        val shape = shapeOf(container.javaClass)
        val addOne = shape.addOne
        if (addOne != null) {
            val added = ArrayList<String>(toAdd.size)
            for (slot in toAdd) {
                try {
                    addOne.invoke(container, slot)
                    added += slot
                } catch (_: Throwable) {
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
                Result(false, toAdd, "mutation_failed", "field")
            }
        }

        return Result(false, emptyList(), "container_without_ignored_slots", "view")
    }

    /** Removes [added] through the first shape that works, returning what it actually removed. */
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

    companion object {

        private const val AIRPLANE = "airplane"
        private const val FIELD = "mIgnoredSlots"
        private const val FIELD_LEGACY = "ignoredSlots"

        /**
         * The reflected API shape for one concrete view class, resolved once by walking the class
         * hierarchy. A null member is a cached negative too.
         */
        private class Shape(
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

        private class DeclaredMembers(val fields: Array<Field>, val methods: Array<Method>)

        private val declared = ConcurrentHashMap<Class<*>, DeclaredMembers>()
        private val shapes = ConcurrentHashMap<Class<*>, Shape>()
        private val fieldScans = AtomicInteger()
        private val methodScans = AtomicInteger()

        private fun shapeOf(type: Class<*>): Shape = shapes.computeIfAbsent(type) { buildShape(it) }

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
            val ignored = (
                fields.firstOrNull { it.name == FIELD }
                    ?: fields.firstOrNull { it.name == FIELD_LEGACY }
                )?.accessible()
            return Shape(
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

        /** True when [container] exposes any measured ignore-list shape. */
        fun supports(container: ViewGroup): Boolean = shapeOf(container.javaClass).supports

        /** The container's own current ignore list, or null when it cannot be read. */
        fun readIgnored(container: ViewGroup): Set<String>? {
            val collection = fieldCollection(container) ?: return null
            val out = LinkedHashSet<String>()
            for (value in collection) {
                if (value is String && value.isNotBlank()) out += value.trim().lowercase()
            }
            return out
        }

        private fun fieldCollection(container: ViewGroup): Collection<*>? {
            val field = shapeOf(container.javaClass).ignoredField ?: return null
            return try {
                field.get(container) as? Collection<*>
            } catch (_: Throwable) {
                null
            }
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

/**
 * Parses `hiddenStockIcons` into container slot names. `slot:` keys are accepted (an occurrence suffix
 * such as `#2` is dropped: the container ignores the slot, not one occurrence); `id:`/`class:` keys
 * have no generic container route and are reported as unsupported to the caller, which logs once.
 */
internal object DuoHideSlots {

    data class Parsed(val slots: List<String>, val unsupported: Boolean)

    fun parse(csv: String): Parsed {
        val slots = LinkedHashSet<String>()
        var unsupported = false
        for (raw in csv.split(',', ';')) {
            val token = raw.trim()
            if (token.isEmpty()) continue
            when {
                token.startsWith("slot:", ignoreCase = true) -> {
                    val name = token.substringAfter(':').substringBefore('#').trim().lowercase()
                    if (name.isNotEmpty()) slots += name
                }
                token.startsWith("id:", ignoreCase = true) ||
                    token.startsWith("class:", ignoreCase = true) -> unsupported = true
            }
        }
        return Parsed(slots.toList(), unsupported)
    }

    /** Every slot readable under [container] except airplane, bounded to one attach-time walk. */
    fun scan(container: ViewGroup): List<String> {
        val out = LinkedHashSet<String>()
        val pending = ArrayDeque<View>()
        val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        pending.add(container)
        var inspected = 0
        while (pending.isNotEmpty() && inspected < 512) {
            val view = pending.removeLast()
            if (!seen.add(view)) continue
            inspected++
            val slot = IosV3IgnoredSlots.readSlot(view)
            if (slot != null && slot != "airplane") out += slot
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) pending.add(view.getChildAt(index))
            }
        }
        return out.toList()
    }
}
