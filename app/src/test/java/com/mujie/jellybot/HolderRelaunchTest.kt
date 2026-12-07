package com.mujie.jellybot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.79: holder 5 + 4 units riding the belt = 9 > 8 (capTotal with belt parking). Relaunching a holder jelly adds
 * no unit, so it must not be called "unsafe" / "plan fails". Before v1.79 the red relaunch was "unsafe" and every search line failed.
 * Board: an outer ring of red cubes (all exposed) around a green core (not exposed).
 */
class HolderRelaunchTest {
    @Test
    fun relaunchWhenOverBudget() {
        val n = 6
        val cells = IntArray(n * n) { i -> val r = i / n; val c = i % n; if (r == 0 || c == 0 || r == n - 1 || c == n - 1) 0 else 1 }
        val red = Rgb(230, 40, 50); val green = Rgb(40, 200, 60)
        val counts = intArrayOf(cells.count { it == 0 }, cells.count { it == 1 })
        val b = Board(n, n, cells, listOf(red, green), counts, 0f, 0f, 30f)
        val holder = arrayOfNulls<Jelly>(5)
        holder[0] = Jelly(true, 0, 220, 1700, red, 30, 0)                  // hits the 20 ring cubes, comes back with 10
        for (i in 1 until 5) holder[i] = Jelly(true, i, 220 + 160 * i, 1700, green, 10, 1)   // dead weight
        val a = Analysis(Screen.GAME, b, holder, emptyList(), emptyList(), emptyList(), null, "")
        a.beltCount = 4; a.beltCap = 5; a.beltFromCounter = true
        val pl = Planner(); pl.capTotal = 8; pl.useSolver = false
        val sb = StringBuilder()
        val d = pl.decide(a, 1_000_000L, sb)
        println(sb.lines().filter { it.contains("cand") || it.startsWith("search") }.joinToString("\n"))
        val h0 = sb.lines().first { it.contains("cand H0") }
        assertFalse("relaunching a holder jelly must not count as over budget: $h0", h0.contains("unsafe") || h0.contains("plan fails"))
        assertTrue(sb.lines().first { it.startsWith("search") }.contains("fail=false"))
    }
}
