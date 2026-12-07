package com.mujie.jellybot

import org.junit.Test
import java.io.File

/**
 * v2.32 A/B replay on a real log: every Claw read of one level, in order, with the deck pointers the phone had, through
 * LevelMemory under five policies — pre-v2.32 (every read repaints every row), v2.32 colours only (unsettled reads leave
 * known rows alone), + memory re-anchoring, + chain anchoring, + both (the v2.32 default). Two independent checks:
 *  1. conservation: per colour the ammo of the whole deck equals the cubes, so remembered ammo above the cubes is wrong;
 *  2. HELD-OUT: the memory as it stood at the end of an attempt predicts the settled Claw rows of the next attempt at
 *     their true deck positions (tools/claw_truth.py) — reads the memory never saw.
 *
 *   python3 tools/claw_replay_prep.py <extracted log> L18 /tmp/claw_l18.tsv
 *   python3 tools/claw_truth.py /tmp/claw_l18.tsv /tmp/claw_l18_truth.tsv
 *   gradle testReleaseUnitTest --tests '*ClawReplayTest*' -DclawReplay=/tmp/claw_l18.tsv -DclawTruth=/tmp/claw_l18_truth.tsv
 * Log 20261207 / L18 (217 reads): held-out 63% / 68% / 92% / 95% / 98%; ammo above the cubes 220 / 260 / 170 / 170 / 80.
 * Not replayed: the front-row repairs between reads (observe needs the frames) and the extra settled read v2.32 takes
 * instead of an unsettled one. The chain policy uses the same alignment rule as claw_truth.py, so for it the held-out
 * number shares the method (not the data) with its yardstick; the conservation check does not.
 */
class ClawReplayTest {
    private fun rgb(h: String) = Rgb(h.substring(1, 3).toInt(16), h.substring(3, 5).toInt(16), h.substring(5, 7).toInt(16))

    private class Read(val time: String, val ptr: IntArray, val x: Float, val numbers: Int, val entries: Int,
                       val cols: List<Pair<Int, List<Pair<Rgb, Int?>>>>, val ropes: List<Pair<Pair<Int, Int>, Pair<Int, Int>>>)

    @Test fun replay() {
        val f = File(System.getProperty("clawReplay")?.takeIf { it.isNotEmpty() } ?: return)
        if (!f.exists()) return
        var clusters = emptyList<Pair<Rgb, Int>>(); var front = emptyList<Triple<Int, Rgb, Int?>>()
        val reads = ArrayList<Read>()
        for (line in f.readLines()) {
            val p = line.split("\t")
            when (p[0]) {
                "#clusters" -> clusters = p[1].split(" ").map { val (c, n) = it.split(":"); rgb(c) to n.toInt() }
                "#front" -> front = p[1].split(" ").map { val (x, c, a) = it.split(":"); Triple(x.toInt(), rgb(c), a.toIntOrNull()) }
                "claw" -> {
                    if (p[5] == "-") continue
                    val (nr, ne) = p[4].split("/").map { it.toInt() }
                    val cols = p[5].split("|").map { part ->
                        val t = part.trim().split(" ", limit = 2)
                        t[0].removePrefix("x").toInt() to t[1].split(",").map { e -> val (c, a) = e.split(":"); rgb(c) to a.toIntOrNull() }
                    }
                    val ropes = Regex("c(\\d+)r(\\d+)-c(\\d+)r(\\d+)").findAll(p.getOrElse(6) { "" }).map { m ->
                        val g = m.groupValues.drop(1).map { it.toInt() }; (g[0] to g[1]) to (g[2] to g[3]) }.toList()
                    reads += Read(p[1], p[2].split(",").map { it.toInt() }.toIntArray(), p[3].toFloat(), nr, ne, cols, ropes)
                }
            }
        }
        // optional ground truth from tools/claw_truth.py: read index -> true deck position per column (-1 = unknown)
        val truth = HashMap<Int, IntArray>()
        System.getProperty("clawTruth")?.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }?.readLines()?.forEach { l ->
            val p = l.split("\t"); truth[p[0].toInt()] = p[1].split(",").map { it.toInt() }.toIntArray() }
        val cl = clusters.map { it.first }; val cubes = clusters.map { it.second }
        val names = cl.map { Palette.cube(it) ?: it.toString() }
        println("${reads.size} claw reads, ${reads.count { !settled(it) }} unsettled; clusters ${names.zip(cubes)}")

        val an = Analyzer()
        fun fam(c: Rgb) = an.matchCluster(c, cl)
        val deck = front.mapIndexed { i, (x, c, a) -> Jelly(false, i, x, 1233, c, a, -1) }
        val start = Analysis(Screen.GAME, null, arrayOfNulls(5), deck, emptyList(), emptyList(), null, "")

        /**
         * One policy over the whole log. Besides the conservation check, the HELD-OUT test: the memory as it stood at the end
         * of an attempt predicts what the settled Claw reads of the NEXT attempt show, at their true deck positions (from that
         * attempt's own chain, tools/claw_truth.py) — the memory never saw those reads, so this is fair to every policy.
         */
        class Result(val name: String, val m: LevelMemory, val ammo: IntArray, val hit: Int, val miss: Int, val missing: Int,
                     val ptrRight: Int, val ptrWrong: Int)
        fun run(name: String, legacy: Boolean, claw: Boolean, chain: Boolean): Result {
            val kv = HashMap<String, String>()
            val m = LevelMemory(object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } })
            m.begin("L18", start, StringBuilder())
            m.legacyOverwrite = legacy; m.anchorOnClaw = claw; m.anchorOnChain = chain
            val sb = StringBuilder()
            var frozen: List<List<Pair<Rgb, Int?>>>? = null
            var hit = 0; var miss = 0; var missing = 0; var ptrRight = 0; var ptrWrong = 0
            var prev: IntArray? = null
            for ((i, r) in reads.withIndex()) {
                val p0 = prev
                if (p0 != null && (r.ptr.indices.any { r.ptr[it] < p0[it] } || (r.ptr.sum() == 0 && p0.sum() > 0))) {
                    frozen = m.columns()                                    // the memory the next attempt starts with
                    m.begin("L18", start, StringBuilder())
                }
                prev = r.ptr
                val tr = truth[i]
                // held-out prediction (before this read is absorbed; the frozen memory is from earlier attempts only)
                if (tr != null && frozen != null && settled(r)) for ((x, rows) in r.cols) {
                    val c = XS.indexOfFirst { kotlin.math.abs(it - x) < 40 }; if (c < 0 || tr[c] < 0) continue
                    for ((k, rc) in rows.withIndex()) {
                        val e = frozen[c].getOrNull(tr[c] + k)
                        when {
                            e == null -> missing++
                            fam(e.first) == fam(rc.first) && (e.second == null || rc.second == null || e.second == rc.second) -> hit++
                            else -> miss++
                        }
                    }
                }
                m.replayPointers(r.ptr)
                m.absorbClaw(r.cols, sb, 0, r.ropes, clean = legacy || settled(r))
                if (tr != null && settled(r)) for (c in 0 until minOf(4, tr.size)) {
                    if (tr[c] < 0) continue
                    if (r.ptr[c] + m.lastAnchor[c] == tr[c]) ptrRight++ else ptrWrong++
                }
            }
            val ammo = IntArray(cl.size)
            for ((c, a) in m.allEntries()) { if (a == null || a <= 0) continue; val k = fam(c); if (k >= 0) ammo[k] += a }
            return Result(name, m, ammo, hit, miss, missing, ptrRight, ptrWrong)
        }
        val res = listOf(run("pre-v2.32 (every read repaints)", true, false, false), run("v2.32 colours only", false, false, false),
            run("v2.32 + memory re-anchoring", false, true, false), run("v2.32 + chain anchoring", false, false, true),
            run("v2.32 + chain, memory where no chain", false, true, true))
        for (r in res) {
            val a = r.ammo; val over = a.indices.sumOf { maxOf(0, a[it] - cubes[it]) }
            println("== ${r.name}")
            println("   ammo/cubes " + a.indices.joinToString(" ") { "${names[it]} ${a[it]}/${cubes[it]}${if (a[it] > cubes[it]) "!" else ""}" })
            println("   total ${a.sum()} for ${cubes.sum()} cubes; above the cubes (impossible): $over; entries ${r.m.allEntries().size}, ${r.m.colourTrust()}, pointer moved ${r.m.reanchored}x")
            if (truth.isNotEmpty()) {
                val n = r.hit + r.miss
                println("   held-out (memory of earlier attempts vs the next attempt's reads): right ${r.hit}/$n (${if (n > 0) 100 * r.hit / n else 0}%), wrong ${r.miss}, not remembered ${r.missing}")
                println("   write position vs the true one: right ${r.ptrRight}, wrong ${r.ptrWrong}")
            }
        }
    }

    private val XS = listOf(173, 298, 423, 548)

    private fun settled(r: Read) = r.x >= Analyzer.CLAW_X_SETTLED && (r.entries == 0 || r.numbers * 2 >= r.entries)
}
