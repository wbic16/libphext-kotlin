package io.phext.libphext

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * Tests for the 0.7.0 scroll stores (DynamicPhext + TransitivePhext):
 * seeded equivalence vs the original string path after EVERY operation,
 * the quarter-full thrash discipline, growth accounting, and the
 * BranchingMap genericity (depth derived, not hardcoded).
 */
class StoresTest {

    private fun coord(library: Long = 1, shelf: Long = 1, series: Long = 1,
                      collection: Long = 1, volume: Long = 1, book: Long = 1,
                      chapter: Long = 1, section: Long = 1, scroll: Long = 1): Coordinate =
        Coordinate(ZCoordinate(library, shelf, series), YCoordinate(collection, volume, book),
                   XCoordinate(chapter, section, scroll))

    private fun stores(buffer: String = ""): List<ScrollStore> =
        listOf(DynamicPhext(buffer), TransitivePhext(buffer))

    @Test
    fun insertConcatenatesAndReplaceOverwrites() {
        for (store in stores()) {
            val c = coord(scroll = 3)
            store.insert(c, "alpha")
            store.insert(c, "+beta")
            assertEquals("alpha+beta", store.fetch(c))
            store.replace(c, "gamma")
            assertEquals("gamma", store.fetch(c))
            assertEquals("gamma", fetch(store.serialize(), c))
            store.remove(c)
            assertEquals("", store.fetch(c))
            assertEquals("", store.serialize())
        }
    }

    @Test
    fun emptyTextEditsFollowNormalizedSemantics() {
        for (store in stores()) {
            val c = coord(section = 2)
            store.insert(c, "")
            assertEquals(0, store.size)
            store.insert(c, "x")
            store.replace(c, "")
            assertEquals(0, store.size)
            assertEquals("", store.serialize())
        }
    }

    @Test
    fun seededEquivalenceVsStringPathAfterEveryOp() {
        val rng = Random(20261124)
        val pool = ArrayList<Coordinate>()
        for (book in 1L..2L) for (chapter in 1L..3L)
            for (section in 1L..4L) for (scroll in 1L..5L)
                pool.add(coord(book = book, chapter = chapter, section = section, scroll = scroll))
        val texts = listOf("a", "scroll text\nwith lines", "phext ".repeat(30), "zz", "1234567890")
        for (store in stores()) {
            var buffer = ""
            val localRng = Random(4242)
            repeat(500) { step ->
                val c = pool[localRng.nextInt(pool.size)]
                val t = texts[localRng.nextInt(texts.size)]
                when (localRng.nextInt(3)) {
                    0 -> { store.insert(c, t); buffer = insert(buffer, c, t) }
                    1 -> { store.replace(c, t); buffer = replace(buffer, c, t) }
                    else -> { store.remove(c); buffer = remove(buffer, c) }
                }
                assertEquals(buffer, store.serialize(),
                    "${store.javaClass.simpleName}: serialization diverged after op $step")
                val probe = pool[localRng.nextInt(pool.size)]
                assertEquals(fetch(buffer, probe), store.fetch(probe),
                    "${store.javaClass.simpleName}: fetch diverged after op $step")
            }
            assertTrue(store.size > 0)
            check(rng.nextInt(1) == 0) // shared seed referenced; per-store rng above is authoritative
        }
    }

    @Test
    fun loadRoundTripsThroughSerialize() {
        var buffer = ""
        for (i in 0 until 40) {
            buffer = insert(buffer, coord(section = (i / 10 + 1).toLong(), scroll = (i % 10 + 1).toLong()),
                            "scroll-$i")
        }
        for (store in stores(buffer)) {
            assertEquals(buffer, store.serialize())
            assertEquals(40, store.size)
        }
    }

    // -- dynamic array discipline --

    @Test
    fun growthDoublesWithLinearCopies() {
        val store = DynamicPhext()
        for (i in 0 until 1000) {
            store.append(coord(scroll = (i + 1).toLong()), "s$i")
        }
        assertEquals(10, store.resizeCount)
        assertEquals(1023, store.elementsCopied)
        assertEquals(1024, store.capacity)
    }

    @Test
    fun noShrinkAtHalfFullAndShrinkAtQuarterFull() {
        val store = DynamicPhext()
        for (i in 0 until 64) store.append(coord(scroll = (i + 1).toLong()), "s$i")
        assertEquals(64, store.capacity)
        for (i in 63 downTo 32) store.remove(coord(scroll = (i + 1).toLong()))
        assertEquals(32, store.size)
        assertEquals(64, store.capacity) // half full: NO shrink (the thrash rule)
        for (i in 31 downTo 16) store.remove(coord(scroll = (i + 1).toLong()))
        assertEquals(16, store.size)
        assertEquals(32, store.capacity) // quarter full: halved exactly once
    }

    @Test
    fun quarterFullRuleDoesNotThrashAtBoundary() {
        val tail = coord(chapter = 2)
        fun filled(shrinkDivisor: Int): DynamicPhext {
            val s = DynamicPhext("", shrinkDivisor)
            for (i in 0 until 64) s.append(coord(scroll = (i + 1).toLong()), "s$i")
            s.resetStats()
            return s
        }
        val good = filled(4)
        repeat(50) { good.insert(tail, "tail"); good.remove(tail) }
        assertEquals(64, good.elementsCopied) // one grow, then hysteresis absorbs all pairs
        val bad = filled(2)
        repeat(50) { bad.insert(tail, "tail"); bad.remove(tail) }
        assertEquals(6400, bad.elementsCopied) // half-full strategy: 100x the copying
    }

    @Test
    fun appendRejectsNonTailCoordinate() {
        val store = DynamicPhext()
        store.append(coord(scroll = 5), "x")
        assertThrows(IllegalArgumentException::class.java) {
            store.append(coord(scroll = 5), "y")
        }
    }

    // -- branching map genericity --

    @Test
    fun branchingMapIsDimensionGeneric() {
        val m3 = BranchingMap<String>(3)
        assertTrue(m3.put(listOf(1, 2, 3), "deep"))
        assertFalse(m3.put(listOf(1, 2, 3), "deep2"))
        assertEquals("deep2", m3.fetch(listOf(1, 2, 3)))
        assertEquals(null, m3.fetch(listOf(1, 2, 4)))
        assertEquals(1, m3.size)
        assertTrue(m3.remove(listOf(1, 2, 3)))
        assertEquals(0, m3.size)
        val m1 = BranchingMap<Int>(1)
        m1.put(listOf(7), 42)
        assertEquals(42, m1.fetch(listOf(7)))
        assertThrows(IllegalArgumentException::class.java) { m3.fetch(listOf(1, 2)) }
        assertThrows(IllegalArgumentException::class.java) { BranchingMap<String>(0) }
    }

    @Test
    fun branchingMapItemsAreInKeyOrder() {
        val m = BranchingMap<String>(2)
        m.put(listOf(2, 1), "b"); m.put(listOf(1, 9), "a2"); m.put(listOf(1, 3), "a1")
        assertEquals(
            listOf(listOf(1L, 3L) to "a1", listOf(1L, 9L) to "a2", listOf(2L, 1L) to "b"),
            m.items())
    }

    @Test
    fun transitiveDepthIsDerivedFromCoordinate() {
        assertEquals(9, TransitivePhext().depth())
        assertEquals(defaultCoordinate().components().size, TransitivePhext().depth())
    }
}
