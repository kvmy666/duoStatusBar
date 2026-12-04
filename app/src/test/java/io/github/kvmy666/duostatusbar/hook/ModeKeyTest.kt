package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R29 lane 1 master-key rules (contract.md §Master key). The inactive mode is never constructed: every
 * switch stops the old owner, proves its [ActiveRegistry] is empty, and only then calls the new factory.
 */
class ModeKeyTest {

    private class FakeRuntime(override val mode: Mode) : ModeRuntime {
        var starts = 0
        var stops = 0

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }
    }

    private class FakeFactory(private val runtime: ModeRuntime) : ModeFactory {
        var created = 0

        override fun create(registry: ActiveRegistry): ModeRuntime {
            created++
            return runtime
        }
    }

    /** A runtime that registers into the key's registry on start and never removes the label on stop. */
    private class LeakyRuntime(
        override val mode: Mode,
        private val registry: ActiveRegistry
    ) : ModeRuntime {
        var starts = 0
        var stops = 0

        override fun start() {
            starts++
            registry.register("leak-${mode.name}")
        }

        override fun stop() {
            stops++
        }
    }

    private class LeakyFactory : ModeFactory {
        var created = 0
        lateinit var runtime: LeakyRuntime

        override fun create(registry: ActiveRegistry): ModeRuntime {
            created++
            runtime = LeakyRuntime(Mode.IOS, registry)
            return runtime
        }
    }

    @Test
    fun `entering the current mode is a no-op`() {
        val key = ModeKey()
        val runtime = FakeRuntime(Mode.IOS)
        val factory = FakeFactory(runtime)
        key.register(Mode.IOS, factory)

        val first = key.enter(Mode.IOS)
        assertTrue(first.built)
        assertEquals(Mode.IOS, key.current())

        val again = key.enter(Mode.IOS)
        assertFalse(again.stopped)
        assertFalse(again.built)
        assertEquals(1, factory.created)
        assertEquals(1, runtime.starts)
        assertEquals(0, runtime.stops)

        // OFF -> OFF is also a no-op.
        val off = ModeKey().enter(Mode.OFF)
        assertFalse(off.stopped)
        assertFalse(off.built)
    }

    @Test
    fun `duo to ios stops duo then builds ios and never recreates the duo factory`() {
        val key = ModeKey()
        var duoStops = 0
        key.attachLegacyDuo { duoStops++ }
        val duoFactory = FakeFactory(FakeRuntime(Mode.DUO))
        key.register(Mode.DUO, duoFactory)
        val iosRuntime = FakeRuntime(Mode.IOS)
        val iosFactory = FakeFactory(iosRuntime)
        key.register(Mode.IOS, iosFactory)

        assertEquals(Mode.DUO, key.current())
        val proof = key.enter(Mode.IOS)

        assertEquals(Mode.DUO, proof.from)
        assertEquals(Mode.IOS, proof.to)
        assertTrue(proof.stopped)
        assertTrue(proof.built)
        assertTrue(proof.leftovers.isEmpty())
        assertNull(proof.error)
        assertEquals(1, duoStops)
        assertEquals(1, iosFactory.created)
        assertEquals(1, iosRuntime.starts)
        assertEquals(0, duoFactory.created)
        assertEquals(Mode.IOS, key.current())
    }

    @Test
    fun `ios to duo is symmetric`() {
        val key = ModeKey()
        val ios = FakeRuntime(Mode.IOS)
        val iosFactory = FakeFactory(ios)
        key.register(Mode.IOS, iosFactory)
        val duo = FakeRuntime(Mode.DUO)
        val duoFactory = FakeFactory(duo)
        key.register(Mode.DUO, duoFactory)

        key.enter(Mode.IOS)
        val proof = key.enter(Mode.DUO)

        assertEquals(Mode.IOS, proof.from)
        assertEquals(Mode.DUO, proof.to)
        assertTrue(proof.stopped)
        assertTrue(proof.built)
        assertEquals(1, ios.stops)
        assertEquals(1, iosFactory.created)
        assertEquals(1, duoFactory.created)
        assertEquals(1, duo.starts)
        assertEquals(Mode.DUO, key.current())
    }

    @Test
    fun `entering off stops the owner and builds nothing`() {
        val key = ModeKey()
        var duoStops = 0
        key.attachLegacyDuo { duoStops++ }
        val proof = key.enter(Mode.OFF)
        assertTrue(proof.stopped)
        assertFalse(proof.built)
        assertEquals(1, duoStops)
        assertEquals(Mode.OFF, key.current())

        val key2 = ModeKey()
        val ios = FakeRuntime(Mode.IOS)
        val factory = FakeFactory(ios)
        key2.register(Mode.IOS, factory)
        key2.enter(Mode.IOS)
        val off = key2.enter(Mode.OFF)
        assertTrue(off.stopped)
        assertFalse(off.built)
        assertEquals(1, ios.stops)
        assertEquals(1, factory.created)
        assertEquals(Mode.OFF, key2.current())
    }

    @Test
    fun `a missing target factory stops the old owner and reports no_factory`() {
        val key = ModeKey()
        var duoStops = 0
        key.attachLegacyDuo { duoStops++ }

        val proof = key.enter(Mode.IOS)

        assertEquals("no_factory", proof.error)
        assertTrue(proof.stopped)
        assertFalse(proof.built)
        assertEquals(1, duoStops)
        assertEquals(Mode.OFF, key.current())
    }

    @Test
    fun `a throwing factory is caught and leaves the key off`() {
        val key = ModeKey()
        key.register(
            Mode.IOS,
            object : ModeFactory {
                override fun create(registry: ActiveRegistry): ModeRuntime =
                    throw IllegalStateException("boom")
            }
        )

        val proof = key.enter(Mode.IOS)

        assertEquals("factory_threw", proof.error)
        assertFalse(proof.built)
        assertEquals(Mode.OFF, key.current())
    }

    @Test
    fun `a runtime that throws on start is caught and leaves the key off`() {
        val key = ModeKey()
        var stops = 0
        key.register(
            Mode.IOS,
            object : ModeFactory {
                override fun create(registry: ActiveRegistry): ModeRuntime = object : ModeRuntime {
                    override val mode = Mode.IOS
                    override fun start() = throw IllegalStateException("start boom")
                    override fun stop() {
                        stops++
                    }
                }
            }
        )

        val proof = key.enter(Mode.IOS)

        assertEquals("factory_threw", proof.error)
        assertFalse(proof.built)
        assertEquals(Mode.OFF, key.current())
        assertEquals(1, stops)
    }

    @Test
    fun `the target runtime starts after the key reports the target mode`() {
        val key = ModeKey()
        var seen: Mode? = null
        key.register(
            Mode.IOS,
            object : ModeFactory {
                override fun create(registry: ActiveRegistry): ModeRuntime = object : ModeRuntime {
                    override val mode = Mode.IOS
                    override fun start() {
                        seen = key.current()
                    }

                    override fun stop() = Unit
                }
            }
        )

        val proof = key.enter(Mode.IOS)

        assertTrue(proof.built)
        assertEquals(Mode.IOS, seen)
        assertEquals(Mode.IOS, key.current())
    }

    @Test
    fun `a runtime that refuses on start is stopped and a later enter builds a fresh runtime`() {
        val key = ModeKey()
        var firstStops = 0
        var freshStarts = 0
        val first = object : ModeRuntime {
            override val mode = Mode.IOS
            override fun start() = throw IllegalStateException("v3 refused")
            override fun stop() {
                firstStops++
            }
        }
        val fresh = object : ModeRuntime {
            override val mode = Mode.IOS
            override fun start() {
                freshStarts++
            }

            override fun stop() = Unit
        }
        var next: ModeRuntime = first
        key.register(
            Mode.IOS,
            object : ModeFactory {
                override fun create(registry: ActiveRegistry): ModeRuntime = next
            }
        )

        val failed = key.enter(Mode.IOS)

        assertEquals("factory_threw", failed.error)
        assertFalse(failed.built)
        assertEquals(Mode.OFF, key.current())
        assertEquals(1, firstStops)

        next = fresh
        val second = key.enter(Mode.IOS)

        assertTrue(second.built)
        assertEquals(Mode.IOS, key.current())
        assertEquals(1, freshStarts)
    }

    @Test
    fun `ios to off to duo without a factory then off leaves no v3 owner and is a final no-op`() {
        // R30 fix 7 regression contract: stopping v3 (IOS -> OFF), trying DUO with no factory, then
        // OFF must stop the v3 runtime once, leave no registry leftovers and end OFF; a second OFF
        // enter is a no-op. If this holds, leaveV3 needs no change.
        val key = ModeKey()
        val v3 = FakeRuntime(Mode.IOS)
        key.register(Mode.IOS, FakeFactory(v3))

        val entered = key.enter(Mode.IOS)
        assertTrue(entered.built)
        assertEquals(1, v3.starts)

        val off = key.enter(Mode.OFF)
        assertTrue(off.stopped)
        assertTrue(off.leftovers.isEmpty())
        assertEquals(1, v3.stops)
        assertEquals(Mode.OFF, key.current())

        val duo = key.enter(Mode.DUO)
        assertEquals("no_factory", duo.error)
        assertTrue(duo.leftovers.isEmpty())
        assertEquals(Mode.OFF, key.current())

        val again = key.enter(Mode.OFF)
        assertFalse(again.stopped)
        assertFalse(again.built)
        assertTrue(again.leftovers.isEmpty())
        assertEquals(1, v3.stops)
        assertEquals(Mode.OFF, key.current())
    }

    @Test
    fun `production DuoHook registers the ios factory but never constructs the v3 engine`() {
        val code = duoHookSource().readText()
        assertFalse("DuoHook must not construct an engine", code.contains("IosV3Engine"))
        assertTrue("the IOS factory must be registered", code.contains("ModeKeyController.register(Mode.IOS"))
    }

    @Test
    fun `a runtime that leaks registry labels is recorded and never built over`() {
        val key = ModeKey()
        val iosFactory = LeakyFactory()
        key.register(Mode.IOS, iosFactory)
        val duoRuntime = FakeRuntime(Mode.DUO)
        val duoFactory = FakeFactory(duoRuntime)
        key.register(Mode.DUO, duoFactory)

        key.enter(Mode.IOS)
        val proof = key.enter(Mode.DUO)

        assertEquals(listOf("leak-IOS"), proof.leftovers)
        assertTrue(proof.stopped)
        assertFalse(proof.built)
        assertEquals(Mode.OFF, key.current())
        assertEquals(2, iosFactory.runtime.stops) // stop once, then once more
        assertEquals(0, duoFactory.created)
        assertEquals(0, duoRuntime.starts)
    }

    @Test
    fun `attach legacy duo sets duo only from off and never constructs`() {
        val key = ModeKey()
        val duoFactory = FakeFactory(FakeRuntime(Mode.DUO))
        key.register(Mode.DUO, duoFactory)
        var stops = 0
        key.attachLegacyDuo { stops++ }

        assertEquals(Mode.DUO, key.current())
        assertEquals(0, duoFactory.created)

        // Not from OFF any more: the second lambda must not replace the stored one.
        key.attachLegacyDuo { stops += 10 }
        assertEquals(Mode.DUO, key.current())

        val ios = FakeRuntime(Mode.IOS)
        key.register(Mode.IOS, FakeFactory(ios))
        val proof = key.enter(Mode.IOS)
        assertTrue(proof.built)
        assertEquals(1, stops)

        // Already IOS: the legacy stop is never called a second time.
        key.enter(Mode.IOS)
        assertEquals(1, stops)
    }

    @Test
    fun `leaving legacy duo stops it exactly once and never re-stops it`() {
        val key = ModeKey()
        var stops = 0
        key.attachLegacyDuo { stops++ }

        // No target factory still stops the legacy owner exactly once (the "no_factory" path).
        val proof = key.enter(Mode.IOS)
        assertEquals("no_factory", proof.error)
        assertTrue(proof.stopped)
        assertEquals(1, stops)

        // A later enter from OFF must not call the now-cleared legacy stop again.
        key.enter(Mode.OFF)
        assertEquals(1, stops)
    }

    @Test
    fun `a false legacy proof leaves the key off and never builds the target`() {
        val key = ModeKey()
        var stops = 0
        key.attachLegacyDuo(stop = { stops++ }, proof = { false })
        val ios = FakeRuntime(Mode.IOS)
        val factory = FakeFactory(ios)
        key.register(Mode.IOS, factory)

        val proof = key.enter(Mode.IOS)

        assertTrue(proof.stopped)
        assertFalse(proof.built)
        assertEquals(listOf("duo:proof"), proof.leftovers)
        assertNull(proof.error)
        assertEquals(Mode.OFF, key.current())
        assertEquals(1, stops)
        assertEquals(0, factory.created)
        assertEquals(0, ios.starts)
    }

    @Test
    fun `a true legacy proof lets the target build`() {
        val key = ModeKey()
        var stops = 0
        key.attachLegacyDuo(stop = { stops++ }, proof = { true })
        val ios = FakeRuntime(Mode.IOS)
        val factory = FakeFactory(ios)
        key.register(Mode.IOS, factory)

        val proof = key.enter(Mode.IOS)

        assertTrue(proof.built)
        assertEquals(1, stops)
        assertEquals(1, factory.created)
        assertEquals(Mode.IOS, key.current())
    }

    @Test
    fun `attach legacy duo after another mode does not switch back`() {
        val key = ModeKey()
        key.register(Mode.IOS, FakeFactory(FakeRuntime(Mode.IOS)))
        key.enter(Mode.IOS)
        var stops = 0

        key.attachLegacyDuo { stops++ }

        assertEquals(Mode.IOS, key.current())
        assertEquals(0, stops)
    }

    @Test
    fun `the active registry registers and removes labels`() {
        val registry = ActiveRegistry()
        assertTrue(registry.empty)

        val remove = registry.register("listener")
        assertFalse(registry.empty)
        assertEquals(listOf("listener"), registry.live())

        remove()
        assertTrue(registry.empty)
        assertTrue(registry.live().isEmpty())

        remove() // idempotent
        assertTrue(registry.empty)
    }

    @Test
    fun `concurrent enters do not double start a runtime`() {
        val key = ModeKey()
        val runtime = FakeRuntime(Mode.IOS)
        val factory = object : ModeFactory {
            var created = 0
            override fun create(registry: ActiveRegistry): ModeRuntime {
                created++
                return runtime
            }
        }
        key.register(Mode.IOS, factory)

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val done = CountDownLatch(2)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())

        repeat(2) {
            Thread {
                try {
                    ready.countDown()
                    go.await()
                    key.enter(Mode.IOS)
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.start()
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(errors.isEmpty())
        assertEquals(1, factory.created)
        assertEquals(1, runtime.starts)
        assertEquals(0, runtime.stops)
    }

    @Test
    fun `five live duo to ios switches release duo before the ios runtime starts`() {
        val key = ModeKey()
        var duoLive = false
        var cycle = -1
        var started = 0
        key.register(
            Mode.IOS,
            object : ModeFactory {
                override fun create(registry: ActiveRegistry): ModeRuntime {
                    val createdIn = cycle
                    // The key calls the factory before it publishes the target mode, so the factory
                    // can see the outgoing owner and decide to defer its first start.
                    assertEquals(
                        "cycle $createdIn: create runs while Duo still owns the key",
                        Mode.DUO,
                        key.current()
                    )
                    return object : ModeRuntime {
                        override val mode = Mode.IOS

                        override fun start() {
                            assertFalse(
                                "cycle $createdIn: the Duo stock must be released before the iOS start",
                                duoLive
                            )
                            started++
                        }

                        override fun stop() = Unit
                    }
                }
            }
        )

        repeat(5) { index ->
            cycle = index
            duoLive = true
            key.attachLegacyDuo(stop = { duoLive = false }, proof = { !duoLive })
            assertEquals("cycle $index: Duo owns the bar", Mode.DUO, key.current())

            val proof = key.enter(Mode.IOS)
            assertTrue("cycle $index: the iOS runtime must build", proof.built)
            assertTrue("cycle $index: the legacy Duo stop must run", proof.stopped)
            assertEquals(Mode.IOS, key.current())

            // leaveV3 path: stop iOS, then the next apply may re-wrap Duo from OFF.
            assertTrue("cycle $index: leaving iOS stops it", key.enter(Mode.OFF).stopped)
            assertEquals(Mode.OFF, key.current())
        }
        assertEquals(5, started)
    }

    private fun duoHookSource(): File {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        return listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
    }
}
