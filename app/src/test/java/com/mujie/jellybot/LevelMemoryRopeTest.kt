package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.10 (refactor R2): remembered ropes never form a group > 3; misread extra ropes are refused; contradictory memories cleared */
class LevelMemoryRopeTest {
    private val xs = listOf(258, 445, 633, 821)
    private val cols = listOf(Rgb(108, 41, 196), Rgb(39, 237, 255), Rgb(200, 210, 220), Rgb(255, 33, 141))
    private fun frame(links: List<Pair<Int, Int>>): Analysis {
        val deck = xs.indices.map { i -> Jelly(false, i, xs[i], 1850, cols[i], 20, i).also { it.row = 0 } }
        val deck2 = xs.indices.map { i -> Jelly(false, i, xs[i], 2040, cols[(i + 1) % 4], 10, i).also { it.row = 1 } }
        for ((a, b) in links) { deck[a].links += deck[b]; deck[b].links += deck[a] }
        return Analysis(Screen.GAME, null, arrayOfNulls(5), deck, deck2, emptyList(), null, "")
    }
    private fun groupsIn(json: String): List<Int> {
        val o = org.json.JSONObject(json); val cs = o.getJSONArray("cols")
        val adj = HashMap<String, MutableSet<String>>()
        for (c in 0 until cs.length()) { val ca = cs.getJSONArray(c); for (r in 0 until ca.length()) { val la = ca.getJSONObject(r).getJSONArray("l")
            for (q in 0 until la.length()) { adj.getOrPut("$c:$r") { HashSet() } += la.getString(q); adj.getOrPut(la.getString(q)) { HashSet() } += "$c:$r" } } }
        val seen = HashSet<String>(); val out = ArrayList<Int>()
        for (k in adj.keys) if (k !in seen) { var n = 0; val st = ArrayDeque(listOf(k)); while (st.isNotEmpty()) { val x = st.removeLast(); if (!seen.add(x)) continue; n++; adj[x]?.forEach { st += it } }; out += n }
        return out
    }

    @Test
    fun misreadRopeCannotGrowAGroupPastThree() {
        val kv = HashMap<String, String>()
        val store = object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } }
        val mem = LevelMemory(store); val sb = StringBuilder()
        mem.begin("L99", frame(emptyList()), sb)
        mem.observe(frame(listOf(0 to 1, 1 to 2)))            // a real triplet D00-D01-D02
        mem.observe(frame(listOf(2 to 3)))                    // one misread frame: D02-D03
        println(mem.notes); println(kv["L99"])
        val g = groupsIn(kv["L99"]!!)
        println("groups $g")
        assertTrue("no remembered group above 3: $g", g.all { it <= 3 })
        assertEquals(3, g.maxOrNull())
    }

    @Test
    fun contradictoryMemoryIsClearedOnLoad() {
        // a stored memory with a chain of 5 (misread ropes piled up)
        val chain = """{"x":[258,445,633,821],"attempts":3,"start":[{"r":108,"g":41,"b":196},{"r":39,"g":237,"b":255},{"r":200,"g":210,"b":220},{"r":255,"g":33,"b":141}],
            "cols":[[{"r":108,"g":41,"b":196,"a":20,"l":["1:0"]},{"r":39,"g":237,"b":255,"a":10,"l":[]}],
                    [{"r":39,"g":237,"b":255,"a":20,"l":["0:0","2:0"]},{"r":200,"g":210,"b":220,"a":10,"l":[]}],
                    [{"r":200,"g":210,"b":220,"a":20,"l":["1:0","3:0"]},{"r":255,"g":33,"b":141,"a":10,"l":[]}],
                    [{"r":255,"g":33,"b":141,"a":20,"l":["2:0","3:1"]},{"r":108,"g":41,"b":196,"a":10,"l":["3:0"]}]],"rules":[]}"""
        val kv = hashMapOf("L98" to chain)
        val store = object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } }
        val mem = LevelMemory(store); val sb = StringBuilder()
        mem.begin("L98", frame(emptyList()), sb)
        println(sb)
        assertTrue(sb.contains("rope ends cleared"))
        assertTrue(groupsIn(kv["L98"]!!).all { it <= 3 })
    }
}
