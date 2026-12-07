package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.32 root cause of part of the L18 losses (log 20261207): a Claw view read while still opening (darker colours, no
 * numbers, a phantom rope) repainted the level memory. The two reads below are real and taken at the SAME deck position:
 * 14:20:21.269 (settled, x=0.65) and 14:20:24.548 (313 ms after the tap, x=0.47, 0 numbers read).
 */
class LevelMemoryClawTest {
    private fun rgb(h: String) = Rgb(h.substring(1, 3).toInt(16), h.substring(3, 5).toInt(16), h.substring(5, 7).toInt(16))
    /** "x173 #323d48:40,#4eb7d0:-1 | x298 …" as printed in the log */
    private fun claw(s: String): List<Pair<Int, List<Pair<Rgb, Int?>>>> = s.split("|").map { part ->
        val t = part.trim().split(" ", limit = 2)
        t[0].removePrefix("x").toInt() to t[1].split(",").map { e -> val (c, a) = e.split(":"); rgb(c) to a.toIntOrNull() }
    }
    private val xs = listOf(171, 297, 422, 547)
    /** the deck front at that moment = row 0 of the settled read */
    private fun front() = Analysis(Screen.GAME, null, arrayOfNulls(5), listOf(
        Jelly(false, 0, xs[0], 1233, rgb("#52aacc"), null, -1).also { it.ice = 6 }, Jelly(false, 1, xs[1], 1233, rgb("#ffff2d"), 20, 2),
        Jelly(false, 2, xs[2], 1233, rgb("#a50502"), 40, 8), Jelly(false, 3, xs[3], 1233, rgb("#ffa01e"), 20, 1)), emptyList(), emptyList(), null, "")
    // L18 board clusters (log 14:18:29)
    private val clusters = listOf("#272f33", "#fb8405", "#fdee05", "#f2b982", "#6a4149", "#fdf3a8", "#0fba62", "#ebebeb", "#8f0209", "#ef0604").map { rgb(it) }
    private val names = listOf("black", "orange", "yellow", "tan", "mauve", "cream", "green", "white", "darkred", "red")
    private fun colourOf(c: Rgb) = names.getOrElse(Analyzer().matchCluster(c, clusters)) { "none" }

    private val settled = "x173 #4ab3cd:-1,#7d5057:20,#7c5057:20,#313d47:20,#313c47:20 | x298 #ffff2f:20,#323d48:20,#a80402:20,#a70403:20,#ff9e1a:20 | " +
        "x423 #a60502:40,#323d48:20,#10cd72:?,#313d47:20,#ff9e1a:? | x548 #ffa11c:20,#4eb7d0:-1,#ffa01b:20,#ffc785:20,#313c47:?"
    private val opening = "x173 #b2e4ee:?,#593036:?,#593037:?,#1b242a:?,#1c242b:? | x298 #e3a50d:?,#1b2329:?,#750005:?,#760005:?,#e06a02:? | " +
        "x423 #750005:?,#1b2329:?,#048d49:?,#1b242a:?,#e06a02:? | x548 #de6802:?,#bbe9f2:?,#df6802:?,#cb8d50:?,#1c242b:?"
    /** the rope traced on the opening frame (not on the settled one, which had c2r2-c3r4) */
    private val phantomRope = listOf((2 to 5) to (3 to 3))

    private fun mem(): Pair<LevelMemory, HashMap<String, String>> {
        val kv = HashMap<String, String>()
        val store = object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } }
        val m = LevelMemory(store); m.begin("L18", front(), StringBuilder())
        return m to kv
    }

    @Test fun theOpeningReadMakesTheYellowLookOrange() {
        assertEquals("yellow", colourOf(rgb("#ffff2f")))
        assertEquals("orange", colourOf(rgb("#e3a50d")))      // same jelly, read 3 s later while the view was opening
    }

    @Test fun unsettledReadNoLongerRepaintsTheMemory() {
        val (m, kv) = mem(); val sb = StringBuilder()
        m.absorbClaw(claw(settled), sb, 0, listOf((2 to 2) to (3 to 4)), clean = true)
        assertEquals("yellow", colourOf(m.entry(1, 0)!!.first))
        assertTrue("a numbered settled read confirms the colour", m.entry(1, 2)!!.third)
        val ropesBefore = kv["L18"]!!.split("\"l\":[\"").size
        // the opening read, flagged unsettled: nothing known changes, its phantom rope is not taken
        m.absorbClaw(claw(opening), sb, 0, phantomRope, clean = false)
        assertEquals("yellow", colourOf(m.entry(1, 0)!!.first))
        assertEquals(20, m.entry(1, 0)!!.second)
        assertEquals("darkred", colourOf(m.entry(1, 2)!!.first))
        assertEquals(ropesBefore, kv["L18"]!!.split("\"l\":[\"").size)
        // even if such a read slipped through as "settled", rows without a number keep their colour
        m.absorbClaw(claw(opening), sb, 0, emptyList(), clean = true)
        assertEquals("yellow", colourOf(m.entry(1, 0)!!.first))
        assertEquals(rgb("#ffc785"), m.entry(3, 3)!!.first)
        println(sb)
        assertTrue(sb.contains("colour(s) kept"))
    }

    @Test fun legacyBehaviourWasTheBug() {
        val (m, kv) = mem(); m.legacyOverwrite = true; val sb = StringBuilder()
        m.absorbClaw(claw(settled), sb, 0, listOf((2 to 2) to (3 to 4)))
        val ropesBefore = kv["L18"]!!.split("\"l\":[\"").size
        m.absorbClaw(claw(opening), sb, 0, phantomRope)
        // pre-v2.32: the yellow 20 is now remembered as an orange 20, and the phantom rope was stored
        assertEquals("orange", colourOf(m.entry(1, 0)!!.first))
        assertTrue(kv["L18"]!!.split("\"l\":[\"").size > ropesBefore)
    }

    @Test fun frontRowRepairsAnOldDarkenedColour() {
        val (m, _) = mem(); m.legacyOverwrite = true
        m.absorbClaw(claw(settled), StringBuilder()); m.absorbClaw(claw(opening), StringBuilder())   // memory as v2.31 left it
        m.legacyOverwrite = false
        assertEquals("orange", colourOf(m.entry(1, 0)!!.first))
        assertFalse("pre-v2.32 rows behind the front were never confirmed", m.entry(1, 2)!!.third)
        // the yellow 20 is at the front of column 1 with its number: the remembered colour is repaired and confirmed
        m.observe(front())
        assertEquals("yellow", colourOf(m.entry(1, 0)!!.first))
        assertTrue(m.entry(1, 0)!!.third)
        assertTrue(m.colourTrust(), m.colourTrust().endsWith("confirmed"))
    }

    @Test fun confirmedFlagSurvivesSaveAndLoadAndOldDataIsUnconfirmed() {
        val (m, kv) = mem()
        m.absorbClaw(claw(settled), StringBuilder())
        val json = kv["L18"]!!
        assertTrue(json.contains("\"ok\":true"))
        val store = object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } }
        val m2 = LevelMemory(store); m2.begin("L18", front(), StringBuilder())
        assertTrue(m2.entry(1, 2)!!.third)
        // a pre-v2.32 memory has no "ok": unconfirmed; the front row confirms itself on the first frame (observe)
        kv["L18"] = json.replace(",\"ok\":true", "").replace("\"ok\":true,", "")
        val m3 = LevelMemory(store); m3.begin("L18", front(), StringBuilder())
        assertFalse(m3.entry(1, 2)!!.third)
        assertFalse(m3.entry(1, 0)!!.third)
        m3.observe(front())
        assertTrue(m3.entry(1, 0)!!.third)
        assertFalse(m3.entry(1, 2)!!.third)
    }
}
