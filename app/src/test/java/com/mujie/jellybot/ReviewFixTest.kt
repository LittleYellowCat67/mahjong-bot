package com.mujie.jellybot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** v1.99: fixes taken from the external review of v1.97. */
class ReviewFixTest {
    private val red = Rgb(230, 40, 50); private val green = Rgb(40, 200, 60)

    /** 6x6: red ring around a green core */
    private fun ring(): Board {
        val n = 6
        val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
        return Board(n, n, cells, listOf(red, green), intArrayOf(cells.count { it == 0 }, cells.count { it == 1 }), 0f, 0f, 30f)
    }

    @Test
    fun lapFromZeroIsTheWholeLap() {
        val b = ring()
        val g1 = b.cells.copyOf(); val g2 = b.cells.copyOf()
        val a1 = Sim.lap(b, intArrayOf(0), intArrayOf(99), g1)
        val a2 = Sim.lapFrom(b, intArrayOf(0), intArrayOf(99), g2, 0)
        assertArrayEquals(a1, a2); assertArrayEquals(g1, g2)
    }

    @Test
    fun ridingJellySkipsLanesItPassed() {
        val b = ring()
        // past the bottom side (6 column lanes): the bottom row's cubes can't be shot any more
        val g = b.cells.copyOf()
        Sim.lapFrom(b, intArrayOf(0), intArrayOf(99), g, b.cols)
        for (c in 1 until b.cols - 1) assertEquals("bottom cube $c must stay", 0, g[(b.rows - 1) * b.cols + c])
        // past the whole lap: nothing is shot
        val g2 = b.cells.copyOf()
        val left = Sim.lapFrom(b, intArrayOf(0), intArrayOf(7), g2, Sim.laneCount(b))
        assertEquals(7, left[0]); assertArrayEquals(b.cells, g2)
    }

    @Test
    fun zeroTwinNextToLivePartnerComesBack() {
        val b = ring()
        val a = Analysis(Screen.GAME, b, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, "")
        val end = Belt.length
        a.belt = listOf(BeltJelly(end - 40f, 0, 0, red, 5), BeltJelly(end - 150f, 0, 0, green, 0),   // twin: red 5 + green 0
            BeltJelly(end - 900f, 0, 0, green, 0))                                                    // lone 0: vanishes
        val pl = Planner()
        assertEquals(2, pl.incoming(a, 100_000))
    }
}

/** v2.00 (log 064931, L56): remembered deep ropes chained the visible front D00 into a 9-jelly group: D00 never offered */
class FutureRopeTest {
    @Test
    fun staleRememberedRopeDoesNotBlockTheFront() {
        val red = Rgb(230, 40, 50); val green = Rgb(40, 200, 60); val blue = Rgb(30, 80, 220)
        val n = 6
        val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
        val b = Board(n, n, cells, listOf(red, green), intArrayOf(cells.count { it == 0 }, cells.count { it == 1 }), 0f, 0f, 30f)
        val xs = listOf(352, 540, 727)
        val deck = listOf(Jelly(false, 0, xs[0], 1850, red, 40, 0), Jelly(false, 1, xs[1], 1850, green, 10, 1), Jelly(false, 2, xs[2], 1850, blue, 10, -1))
        deck.forEach { it.row = 0 }
        val deck2 = listOf(Jelly(false, 0, xs[0], 2040, green, 10, 1), Jelly(false, 1, xs[1], 2040, green, 10, 1), Jelly(false, 2, xs[2], 2040, green, 10, 1))
        deck2.forEach { it.row = 1 }
        // column 1's deep rows: a chain of 4 roped to each other, the first one "roped" to the visible front of column 0
        val fut = mapOf(
            1 to listOf(FutureJelly(green, 10, listOf(0 to 0, 1 to 3)), FutureJelly(green, 10, listOf(1 to 2, 1 to 4)),
                FutureJelly(green, 10, listOf(1 to 3, 1 to 5)), FutureJelly(green, 10, listOf(1 to 4))))
        val a = Analysis(Screen.GAME, b, arrayOfNulls(5), deck, deck2, emptyList(), null, "")
        a.beltCount = 0; a.beltCap = 5; a.beltFromCounter = true
        val pl = Planner(); pl.capTotal = 8; pl.useSolver = false
        val sb = StringBuilder()
        pl.decide(a, 1_000_000L, sb, fut)
        println(sb.lines().filter { it.contains("cand") || it.contains("rope") || it.startsWith("deck groups") }.joinToString("\n"))
        org.junit.Assert.assertTrue("D00 must be a candidate", sb.lines().any { it.contains("cand D00") })
        val groups = sb.lines().first { it.startsWith("deck groups") }.removePrefix("deck groups: ").trim().split(" ")
        org.junit.Assert.assertTrue("no group above 3: $groups", groups.all { it.split("+").size <= 3 })
    }
}

/** v2.05b (log 085009, L59): D00 purple 40 roped (behind the cloth) to c1 r2; vision attached the rope to D10 instead */
class MisattributedRopeTest {
    @Test
    fun rememberedRopeKeptWhenTheJellyShowsSomeRope() {
        val red = Rgb(230, 40, 50); val green = Rgb(40, 200, 60); val purple = Rgb(108, 41, 196)
        val n = 6
        val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
        val b = Board(n, n, cells, listOf(purple, green), intArrayOf(cells.count { it == 0 }, cells.count { it == 1 }), 0f, 0f, 30f)
        val xs = listOf(258, 445)
        val d00 = Jelly(false, 0, xs[0], 1850, purple, 40, 0).also { it.row = 0 }
        val d01 = Jelly(false, 1, xs[1], 1850, red, 10, -1).also { it.row = 0 }
        val d10 = Jelly(false, 0, xs[0], 2040, green, 10, 1).also { it.row = 1 }
        val d11 = Jelly(false, 1, xs[1], 2040, green, 10, 1).also { it.row = 1 }
        d00.links += d10; d10.links += d00                       // what vision saw (wrong partner)
        val fut = mapOf(1 to listOf(FutureJelly(green, 20, listOf(0 to 0))))   // memory: c1 r2 -> D00 (right)
        val a = Analysis(Screen.GAME, b, arrayOfNulls(5), listOf(d00, d01), listOf(d10, d11), emptyList(), null, "")
        a.beltCount = 0; a.beltCap = 5; a.beltFromCounter = true
        val pl = Planner(); pl.capTotal = 8; pl.useSolver = false
        val sb = StringBuilder()
        pl.decide(a, 1_000_000L, sb, fut)
        println(sb.lines().filter { it.contains("cand") || it.contains("rope") || it.startsWith("deck groups") }.joinToString("\n"))
        org.junit.Assert.assertFalse("D00 waits for its deep partner", sb.lines().any { it.contains("cand D00") && it.contains("OK") })
    }
}
