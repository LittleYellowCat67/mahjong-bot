package com.mujie.jellybot

import org.junit.Test
import java.io.DataInputStream
import java.io.File
import kotlin.random.Random

/**
 * Synthetic full-knowledge levels: take a real board, build a random deck whose ammo per colour equals
 * the cube count (as the game's levels appear to be designed), and see whether the solver finds a plan.
 */
class SolverTest {
    @Test
    fun solveSynthetic() {
        val f = File(System.getProperty("board")?.takeIf { it.isNotEmpty() } ?: return)
        if (!f.exists()) return
        val ins = DataInputStream(f.inputStream().buffered())
        val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
        val a0 = Analyzer().analyze(Img(w, h, px))
        val board = a0.board ?: return
        val counts = IntArray(board.clusters.size); for (v in board.cells) if (v >= 0) counts[v]++
        println("board ${board.cols}x${board.rows} total=${board.total} counts=${counts.toList()}")
        val seeds = (System.getProperty("seeds")?.takeIf { it.isNotEmpty() } ?: "1,2,3,4,5").split(",").map { it.toInt() }
        for (seed in seeds) {
            val rnd = Random(seed)
            val units = ArrayList<Pair<Int, Int>>()     // (cluster, ammo)
            for (c in counts.indices) {
                var left = counts[c]
                while (left > 0) { val a = minOf(left, listOf(10, 20, 20, 30, 40, 40).random(rnd)); units += c to a; left -= a }
            }
            units.shuffle(rnd)
            val nCols = 4
            val cols = List(nCols) { ArrayList<Pair<Int, Int>>() }
            units.forEachIndexed { i, u -> cols[i % nCols] += u }
            val xs = listOf(258, 446, 634, 822)
            val deck = cols.mapIndexed { ci, l -> Jelly(false, ci, xs[ci], 1850, board.clusters[l[0].first], l[0].second, l[0].first).also { it.row = 0 } }
            val deck2 = cols.mapIndexedNotNull { ci, l -> l.getOrNull(1)?.let { Jelly(false, ci, xs[ci], 2040, board.clusters[it.first], it.second, it.first).also { j -> j.row = 1 } } }
            val fut = HashMap<Int, List<FutureJelly>>()
            cols.forEachIndexed { ci, l -> if (l.size > 2) fut[ci] = l.drop(2).map { FutureJelly(board.clusters[it.first], it.second, emptyList()) } }
            val a = Analysis(Screen.GAME, board, arrayOfNulls(5), deck, deck2, emptyList(), null, "")
            a.beltCount = 0; a.beltCap = 5; a.beltFromCounter = true
            val pl = Planner(); pl.solveMs = (System.getProperty("solveMs")?.takeIf { it.isNotEmpty() } ?: "12000").toLong()
            val sb = StringBuilder()
            val t = System.currentTimeMillis()
            pl.decide(a, 0, sb, fut)
            println("seed $seed: ${units.size} jellies, depth ${cols.map { it.size }}, ${System.currentTimeMillis() - t}ms")
            println(sb.lines().filter { it.startsWith("solver") || it.startsWith("ammo") }.joinToString("\n"))
        }
    }
}
