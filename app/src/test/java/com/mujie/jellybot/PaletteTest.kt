package com.mujie.jellybot

import org.junit.Test
import java.io.File

/**
 * Replays jelly colours from exported logs against the board clusters of the same analysis and prints every
 * (jelly colour, family, matched cluster) once. Run:
 *   JB_LOGS=/path/log.txt:/path/frames gradle testDebugUnitTest --tests '*PaletteTest*' -i
 */
class PaletteTest {
    private fun hex(s: String) = Rgb(s.substring(1, 3).toInt(16), s.substring(3, 5).toInt(16), s.substring(5, 7).toInt(16))

    @Test
    fun replay() {
        val paths = (System.getenv("JB_LOGS") ?: return).split(":").map { File(it) }
        val files = paths.flatMap { if (it.isDirectory) it.listFiles()!!.filter { f -> f.name.endsWith(".txt") }.sorted() else listOf(it) }
        val an = Analyzer()
        val clRe = Regex("""^\S*\s+([A-Z]): (#\w{6}) n=(\d+)""")
        val jRe = Regex("""\b(D\d\d|H\d)\(\d+,\d+\)(#\w{6})""")
        val bRe = Regex("""@\d+(#\w{6})""")
        val seen = HashSet<String>()
        var clusters = ArrayList<Rgb>(); var pending = ArrayList<Pair<String, Rgb>>()
        fun flush() {
            if (clusters.isEmpty()) return
            for ((kind, c) in pending) {
                val lim = if (kind == "deck2") 190f else 150f
                val i = an.matchCluster(c, clusters, lim)
                val old = an.directMatch(c, clusters, lim)
                val tag = "$kind $c fam=${Palette.jelly(c) ?: "?"} -> ${if (i >= 0) "${'A' + i} ${clusters[i]} (${Palette.cube(clusters[i]) ?: "?"})" else "none"}" +
                    if (old != i) "   [v1.58 direct: ${if (old >= 0) "${'A' + old} ${clusters[old]}" else "none"}]" else ""
                if (seen.add(tag)) println(tag)
            }
            pending = ArrayList()
        }
        var inClusters = false
        for (f in files) for (ln in f.readLines()) {
            val m = clRe.find(ln)
            if (m != null) {
                if (!inClusters) { clusters = ArrayList(); inClusters = true }
                clusters += hex(m.groupValues[2]); continue
            }
            // the jelly lines of one analysis come before its cluster list: match them once the list is read
            if (inClusters) { inClusters = false; flush() }
            if (ln.contains("deck=[") || ln.contains("deck2=[") || ln.contains("holder=[")) {
                for (j in jRe.findAll(ln)) {
                    val k = j.groupValues[1]
                    pending += (if (k.startsWith("H")) "holder" else if (k.startsWith("D1")) "deck2" else "deck") to hex(j.groupValues[2])
                }
            }
            if (ln.contains("belt=[@")) for (j in bRe.findAll(ln)) pending += "belt" to hex(j.groupValues[1])
        }
        flush()
        println("cluster families:")
        val cl = HashSet<Rgb>()
        for (f in files) for (ln in f.readLines()) clRe.find(ln)?.let { cl += hex(it.groupValues[2]) }
        for (c in cl.sortedBy { it.hue }) println("  $c -> ${Palette.cube(c) ?: "?"}")
    }

    /** v1.84 (log 185324, L42): slate jelly vs a slate and a neutral gray cluster; the old two-slate case stays */
    @Test
    fun slateVsNeutralGray() {
        val an = Analyzer()
        check(an.matchCluster(hex("#646891"), listOf(hex("#515570"), hex("#575d65"))) == 0) { "slate jelly -> neutral gray" }
        check(an.matchCluster(hex("#646891"), listOf(hex("#565874"), hex("#60637f"))) == 1) { "light slate jelly" }
        check(an.matchCluster(hex("#464a73"), listOf(hex("#565874"), hex("#60637f"))) == 0) { "dark slate jelly" }
    }
}
