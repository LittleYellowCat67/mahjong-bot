package com.mujie.jellybot

import org.junit.Test
import java.io.DataInputStream
import java.io.File

class AnalyzerTest {
    @Test fun shots() {
        // v2.32: data-driven (-Dshots=<dir of .raw screenshots>); skipped without data like the other replay tests
        val dir = File(System.getProperty("shots")?.takeIf { it.isNotEmpty() } ?: return)
        if (!dir.isDirectory) return
        // ammo values read off the screenshots by hand (OCR is Android-only)
        val ammo = mapOf(
            "c10577c1" to listOf(40, 50), "L5" to listOf(20, 40),
            "61aea616" to listOf(40, 30), "e53f7013" to listOf(10), "28ff1e8f" to listOf(50)
        )
        val holderAmmo = mapOf("e53f7013" to listOf(1), "28ff1e8f" to listOf(32, 17, 15), "L5" to listOf(40, 50, 20))
        var claw: List<Pair<Int, List<Pair<Rgb, Int?>>>> = emptyList()
        val shared = Analyzer(); val useShared = !System.getProperty("shared").isNullOrEmpty()
        for (f in dir.listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val t0 = System.nanoTime()
            val an = if (useShared) shared else Analyzer()
            val a = an.analyze(Img(w, h, px))
            val ms = (System.nanoTime() - t0) / 1e6
            var ms2 = 1e9; repeat(6) { val t1 = System.nanoTime(); an.analyze(Img(w, h, px)); ms2 = minOf(ms2, (System.nanoTime() - t1) / 1e6) }
            println("quick: game=${an.quickIsGame(Img(w, h, px))} holder=${an.quickHolder(Img(w, h, px)).map { it != null }}")
            println("===== ${f.name} -> ${a.screen} tap=${a.tap} tap2=${a.tap2} lives=${a.lives}  analyze=%.0fms (cached grid %.0fms)".format(ms, ms2))
            println(a.log)
            if (a.screen == Screen.CLAW) claw = a.clawCols
            if (a.screen == Screen.GAME) {
                println("AMMO holder=${a.holder.map { it?.ammo }} deck=${a.deck.map { it.ammo }} deck2=${a.deck2.map { it.ammo }} belt=${a.beltCount}/${a.beltCap} fromCounter=${a.beltFromCounter}")
                a.board?.let { bd -> println("EXPOSED per cluster: " + Sim.exposed(bd, bd.cells, bd.clusters.size).toList()) }
                val sb = StringBuilder()
                val pl = Planner()
                val fronts = a.deck.sortedBy { it.x }
                val fut = HashMap<Int, List<FutureJelly>>()
                for ((ci, f) in fronts.withIndex()) { val cc = claw.firstOrNull { kotlin.math.abs(it.first - f.x) < 60 } ?: continue
                    if (cc.second.size > 2) fut[ci] = cc.second.drop(2).map { FutureJelly(it.first, it.second, emptyList()) } }
                if (fut.isNotEmpty()) println("FUTURE from claw: " + fut.mapValues { it.value.size })
                pl.lostBefore = !System.getProperty("lost").isNullOrEmpty()
                pl.solveMs = (System.getProperty("solveMs") ?: "").toLongOrNull() ?: 12000L
                pl.trackBelt(a, 0, sb)
                val tp = System.nanoTime(); val d = pl.decide(a, 0, sb, fut); println("PLAN ms=%.0f".format((System.nanoTime() - tp) / 1e6))
                println(sb); println("DECISION $d")
                // same screen 1 s later = the tap did nothing
                val sb2 = StringBuilder(); val d2 = pl.decide(a, 1000, sb2)
                println(sb2.lines().filter { "effect" in it || "banned" in it }.joinToString("\n")); println("DECISION2 $d2")
            }
        }
    }
}
