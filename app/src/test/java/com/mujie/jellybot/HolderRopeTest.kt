package com.mujie.jellybot

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.80 (log 161817, L34): a yellow 40 + purple 0 + green 10 triplet landed in slots 1-3 behind a dark jelly. The dark
 * one left, the holder closed up to slots 0-2. Arrival times were per SLOT, so the triplet looked like it arrived
 * 20 s apart, its ropes were dropped and H0 was tapped again and again with 1 seat free.
 */
class HolderRopeTest {
    private fun j(i: Int, c: Rgb, ammo: Int, cl: Int) = Jelly(true, i, 165 + 187 * i, 1640, c, ammo, cl)
    private fun link(a: Jelly, b: Jelly) { a.links += b; b.links += a }

    /** a full game frame: belt tracking + a decision (both record holder arrivals) */
    private fun feed(pl: Planner, a: Analysis, t: Long) {
        a.beltCount = 4; a.beltCap = 5; a.beltFromCounter = true
        pl.trackBelt(a, t, StringBuilder()); pl.decide(a, t, StringBuilder()); pl.undoLast(t)
    }

    @Test
    fun ropesSurviveCloseUp() {
        val n = 6
        val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
        val yel = Rgb(255, 250, 45); val pur = Rgb(188, 34, 255); val grn = Rgb(32, 162, 33); val dark = Rgb(48, 60, 70)
        val b = Board(n, n, cells, listOf(yel, pur), intArrayOf(cells.count { it == 0 }, cells.count { it == 1 }), 0f, 0f, 30f)
        val pl = Planner(); pl.capTotal = 8; pl.useSolver = false
        // t = 0: dark jelly in slot 0, the triplet lands in slots 1-3 (dark one has been there long before)
        val h0 = arrayOfNulls<Jelly>(5); h0[0] = j(0, dark, 40, -1)
        feed(pl, Analysis(Screen.GAME, b, h0, emptyList(), emptyList(), emptyList(), null, ""), 0L)
        val h1 = arrayOfNulls<Jelly>(5); h1[0] = j(0, dark, 40, -1)
        h1[1] = j(1, yel, 40, 0); h1[2] = j(2, pur, 0, 1); h1[3] = j(3, grn, 10, -1)
        link(h1[1]!!, h1[2]!!); link(h1[2]!!, h1[3]!!)
        feed(pl, Analysis(Screen.GAME, b, h1, emptyList(), emptyList(), emptyList(), null, ""), 20_000L)
        // t = 25 s: the dark one left, the holder closed up
        val h2 = arrayOfNulls<Jelly>(5)
        h2[0] = j(0, yel, 40, 0); h2[1] = j(1, pur, 0, 1); h2[2] = j(2, grn, 10, -1)
        link(h2[0]!!, h2[1]!!); link(h2[1]!!, h2[2]!!)
        val a = Analysis(Screen.GAME, b, h2, emptyList(), emptyList(), emptyList(), null, "")
        a.beltCount = 4; a.beltCap = 5; a.beltFromCounter = true
        val sb = StringBuilder()
        pl.trackBelt(a, 25_000L, sb)
        val d = pl.decide(a, 25_000L, sb)
        val groups = sb.lines().first { it.startsWith("holderGroups") }
        println(groups); println("decision: ${d?.reason}")
        assertTrue("triplet must stay one group: $groups", groups.contains("0:40+1:0+-1:10"))
        assertTrue("must not tap the roped yellow with 1 seat free", d?.jelly == null)
    }
}
