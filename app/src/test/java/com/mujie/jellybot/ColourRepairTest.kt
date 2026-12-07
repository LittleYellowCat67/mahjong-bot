package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.32: the planner refuses to count on more ammo than a colour has cubes. Remembered jellies of an over-full colour
 * whose colour was never confirmed become 'unknown colour' (log 20261207, L18: "COLOUR CHECK" orange up to 520 ammo for 290 cubes).
 */
class ColourRepairTest {
    private val orange = Rgb(0xfb, 0x84, 0x05); private val yellow = Rgb(0xfd, 0xee, 0x05)

    private fun board(): Board {
        val cols = 10; val rows = 4
        val cells = IntArray(cols * rows) { i -> if (i / cols < 2) 0 else 1 }      // 20 orange cubes on top, 20 yellow below
        return Board(cols, rows, cells, listOf(orange, yellow), intArrayOf(20, 20), 300f, 400f, 40f)
    }

    private fun run(verified: Boolean): Pair<Planner, String> {
        val b = board()
        val deck = listOf(Jelly(false, 0, 258, 1850, Rgb(0xff, 0xa0, 0x1c), 10, 0).also { it.row = 0 })
        val deck2 = listOf(Jelly(false, 0, 258, 2040, Rgb(0xff, 0xff, 0x2e), 10, 1).also { it.row = 1 })
        // remembered: four "orange" 10s read from an opening Claw view (#e06a02 = darkened, really yellow/tan)
        val fut = mapOf(0 to List(4) { FutureJelly(Rgb(0xe0, 0x6a, 0x02), 10, emptyList(), verified) })
        val a = Analysis(Screen.GAME, b, arrayOfNulls(5), deck, deck2, emptyList(), null, "")
        a.beltCount = 0; a.beltCap = 5; a.beltFromCounter = true
        val pl = Planner(); pl.solveMs = 200; pl.capTotal = 8
        val sb = StringBuilder()
        pl.decide(a, 0, sb, fut)
        return pl to sb.toString()
    }

    @Test fun unconfirmedRememberedJelliesOfAnOverfullColourBecomeUnknown() {
        val (pl, log) = run(verified = false)
        println(log.lines().filter { it.startsWith("COLOUR") || it.startsWith("ammo vs") || it.startsWith("deck groups") }.joinToString("\n"))
        assertTrue(log, log.contains("COLOUR REPAIR"))
        assertEquals(3, pl.stats.repaired)                   // 50 orange ammo -> 20 = the 20 cubes
        assertTrue(log.contains("ammo vs cubes per colour: 0:20/20"))
        assertFalse(log.contains("COLOUR CHECK"))
    }

    @Test fun confirmedJelliesAreNeverTouched() {
        val (pl, log) = run(verified = true)
        assertEquals(0, pl.stats.repaired)
        assertFalse(log.contains("COLOUR REPAIR"))
        assertTrue("the old warning still shows the contradiction", log.contains("COLOUR CHECK"))
    }

    @Test fun searchStatsAreFilled() {
        val (pl, _) = run(verified = false)
        assertTrue(pl.stats.rootMoves >= 1)
        assertTrue(pl.stats.nodes > 0)
        assertTrue(pl.stats.depth >= 1)
        assertTrue(pl.stats.cands.isNotEmpty())
    }
}
