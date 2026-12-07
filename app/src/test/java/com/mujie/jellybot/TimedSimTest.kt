package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.12 (refactor R4): the time-based belt simulation follows the user-confirmed rules */
class TimedSimTest {
    // 6x6 board inside the belt: an outer ring of red (0) around green (1)
    private val n = 6
    private val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
    private val board = Board(n, n, cells, listOf(Rgb(230, 40, 50), Rgb(40, 200, 60)), intArrayOf(20, 16), 300f, 500f, 60f)
    private val sim = TimedSim(board, 1f, 0, 0.7f)

    @Test
    fun lanesCoverAllFourSides() {
        val sides = sim.lanes.filter { it >= 0 }.map { it / 1000 }.toSet()
        println("lanes=${sim.lanes.count { it >= 0 }} sides=$sides stepMs=${sim.stepMs}")
        assertEquals(setOf(0, 1, 2, 3), sides)
        assertEquals(4 * n, sim.lanes.filter { it >= 0 }.toSet().size)
    }

    @Test
    fun singleThatEmptiesFreesItsSeat() {
        val r = sim.run(cells, listOf(TimedSim.Rider(0f, intArrayOf(0), intArrayOf(12), "new")), holderNow = 2)
        println("hits=${r.hitsOf("new")} seatFrees=${r.seatFrees} landings=${r.landings}")
        assertEquals(12, r.hitsOf("new"))
        assertEquals(1, r.seatFrees.size)          // rule 2: vanished, seat free at once
        assertTrue(r.landings.isEmpty())
    }

    @Test
    fun frontRiderTakesTheTargetsFirst() {
        // user rule 11/30: two red jellies share the red cubes; the one ahead gets them
        val ahead = TimedSim.Rider(200f, intArrayOf(0), intArrayOf(15), "ahead")
        val behind = TimedSim.Rider(0f, intArrayOf(0), intArrayOf(15), "behind")
        val r = sim.run(cells, listOf(ahead, behind), holderNow = 0)
        println("ahead=${r.hitsOf("ahead")} behind=${r.hitsOf("behind")}")
        assertEquals(20, r.hitsOf("ahead") + r.hitsOf("behind"))
        assertTrue(r.hitsOf("ahead") > r.hitsOf("behind"))
    }

    @Test
    fun zeroTwinMemberComesBackAndGroupLandsOneByOne() {
        // green triplet: green cubes are walled in -> hits nothing, comes back with 3 members (one already at 0)
        val trip = TimedSim.Rider(0f, intArrayOf(1, 1, 1), intArrayOf(5, 0, 7), "trip")
        val r = sim.run(cells, listOf(trip), holderNow = 3, returnGapMs = 150)
        println("landings=${r.landings} peak=${r.peakHolder} overflowAt=${r.overflowAt}")
        assertEquals(3, r.landings.size)                       // rule 1: the 0 member lands too
        assertEquals(150L, r.landings[1].first - r.landings[0].first)   // rule 3: one by one
        assertTrue(r.overflow)                                 // 3 + 3 > 5: the third member overflows
        assertEquals(r.landings[2].first, r.overflowAt)
    }
}

class TimedSimResendTest {
    private val n = 6
    private val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
    private val board = Board(n, n, cells, listOf(Rgb(230, 40, 50), Rgb(40, 200, 60)), intArrayOf(20, 16), 300f, 500f, 60f)

    @Test
    fun parkingAbsorbsSingleReturnsButNotABurst() {
        val sim = TimedSim(board, 1f, 0, 0.7f)
        // two green singles (hit nothing) come back far apart: holder 4 -> each is re-sent before the next lands
        val apart = listOf(TimedSim.Rider(300f, intArrayOf(1), intArrayOf(5), "a"), TimedSim.Rider(0f, intArrayOf(1), intArrayOf(5), "b"))
        val r1 = sim.run(cells, apart, holderNow = 4, horizonMs = 8000, reparkAt = 4, reactMs = 200)
        println("apart: peak=${r1.peakHolder} overflow=${r1.overflowAt} resends=${r1.resends}")
        assertTrue(!r1.overflow && r1.resends >= 1)
        // a green triplet lands 3 members 120 ms apart on a holder of 4: the bot can't react in between
        val burst = listOf(TimedSim.Rider(0f, intArrayOf(1, 1, 1), intArrayOf(5, 5, 5), "t"))
        val r2 = sim.run(cells, burst, holderNow = 4, horizonMs = 8000, reparkAt = 4, reactMs = 200)
        println("burst: peak=${r2.peakHolder} overflow=${r2.overflowAt}")
        assertTrue(r2.overflow)
    }
}
