package com.mujie.jellybot

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Rope tracing in the Claw view (whole deck visible).
 *
 * A rope runs straight from one jelly's centre to its partner's centre and is drawn half in each jelly's colour:
 * the colour change sits exactly at the middle. So: follow the rope out of jelly A while it has A's colour,
 * find where the colour changes (M), and the partner is at B = 2·M − A — even when B is off screen.
 * Jellies in between hide the rope; while inside another body we just keep going straight.
 * A link is kept only if it checks out: both ends trace to each other, or the far end is out of view /
 * its body has the rope's second colour.
 */
object Ropes {
    private fun d(a: Rgb, r: Int, g: Int, b: Int) = abs(a.r - r) + abs(a.g - g) + abs(a.b - b)

    class Cell(val col: Int, val row: Int, val x: Int, val y: Int, val color: Rgb)

    /** returns pairs (col,row)-(col,row); rows may lie beyond the visible ones */
    fun trace(img: Img, cells: List<Cell>, colX: List<Int>, y0: Int, pitch: Int, s: Float, log: StringBuilder?): List<Pair<Pair<Int, Int>, Pair<Int, Int>>> {
        fun X(v: Int) = (v * s).roundToInt()
        val bg = run {
            val xs = (X(30)..X(70) step 4).map { img.c(it, y0) }
            Rgb(xs.map { (it shr 16) and 255 }.sorted()[xs.size / 2], xs.map { (it shr 8) and 255 }.sorted()[xs.size / 2], xs.map { it and 255 }.sorted()[xs.size / 2])
        }
        fun px(x: Double, y: Double): Rgb? { val xi = x.roundToInt(); val yi = y.roundToInt(); return if (xi in 0 until img.w && yi in 0 until img.h) Rgb.of(img.c(xi, yi)) else null }
        fun isBg(c: Rgb) = d(c, bg.r, bg.g, bg.b) < 40
        fun isDark(c: Rgb) = maxOf(c.r, c.g, c.b) < 70
        val hw = X(70); val hh = X(78)
        fun inBody(x: Double, y: Double, skip: Cell?): Boolean {
            for (cx in colX) {
                // rows continue below the screen too
                var r = 0
                while (true) {
                    val cy = y0 + pitch * r; if (cy > y + hh + pitch) break
                    if (!(skip != null && abs(skip.x - cx) < X(20) && skip.y == cy) && abs(x - cx) < hw && abs(y - cy) < hh) return true
                    r++
                }
            }
            return false
        }
        class T(val a: Cell, val start: Pair<Double, Double>, val lastA: Pair<Double, Double>, val bcol: Rgb, val b: Pair<Int, Int>, val seg: Double)
        val res = HashMap<Pair<Int, Int>, T>()
        for (c in cells) {
            if (isBg(c.color)) continue
            val col = c.color
            // where does a rope of this jelly's colour leave the body?
            var start: Triple<Double, Double, Double>? = null
            loop@ for (ang in 0 until 360 step 4) {
                val t = Math.toRadians(ang.toDouble())
                for (rad in intArrayOf(100, 108)) {
                    val x = c.x + X(rad) * cos(t); val y = c.y + X(rad) * sin(t)
                    val p = px(x, y) ?: continue
                    if (inBody(x, y, null)) continue
                    if (d(p, col.r, col.g, col.b) < 60 && !isBg(p)) { start = Triple(t, x, y); break@loop }
                }
            }
            val st = start ?: continue
            var x = st.second; var y = st.third
            var dx = cos(st.first); var dy = sin(st.first)
            var lastA = x to y; var firstB: Pair<Double, Double>? = null; var bcol: Rgb? = null
            for (step in 0 until 400) {
                val nx = x + dx * X(5); val ny = y + dy * X(5)
                if (ny > img.h + X(400)) break
                if (inBody(nx, ny, c) || ny >= img.h) { x = nx; y = ny; continue }      // hidden behind a jelly (or below the screen)
                val aa = ArrayList<Double>(); val bb = ArrayList<Pair<Double, Rgb>>()
                var k = -X(12)
                while (k <= X(12)) {
                    val q = px(nx - dy * k, ny + dx * k)
                    if (q != null && !isBg(q) && !isDark(q)) { if (d(q, col.r, col.g, col.b) < 60) aa += k.toDouble() else bb += k.toDouble() to q }
                    k += 2
                }
                if (aa.isNotEmpty()) {
                    val kk = aa.average(); x = nx - dy * kk; y = ny + dx * kk; lastA = x to y
                    val vx = x - c.x; val vy = y - c.y; val l = hypot(vx, vy); dx = vx / l; dy = vy / l
                    continue
                }
                if (bb.isNotEmpty()) {
                    val kk = bb.map { it.first }.average()
                    firstB = (nx - dy * kk) to (ny + dx * kk); bcol = bb[bb.size / 2].second; break
                }
                x = nx; y = ny
            }
            val fb = firstB ?: continue
            val seg = hypot(lastA.first - st.second, lastA.second - st.third)
            if (seg < X(25)) continue
            val mx = (lastA.first + fb.first) / 2; val my = (lastA.second + fb.second) / 2
            val bx = 2 * mx - c.x; val by = 2 * my - c.y
            val bc = colX.indices.minByOrNull { abs(colX[it] - bx) } ?: continue
            val br = ((by - y0) / pitch).roundToInt()
            if (bc == c.col && br == c.row) continue
            if (br < 0) continue                                  // nothing is in front of the front row
            res[c.col to c.row] = T(c, st.second to st.third, lastA, bcol!!, bc to br, seg)
        }
        val out = LinkedHashSet<Pair<Pair<Int, Int>, Pair<Int, Int>>>()
        for ((k, t) in res) {
            val b = t.b
            val bCell = cells.firstOrNull { it.col == b.first && it.row == b.second }
            val ok = when {
                bCell == null -> t.seg > X(40)                                 // far end out of view
                res[b]?.b == k -> true                                         // both ends agree
                else -> res[b] == null && d(bCell.color, t.bcol.r, t.bcol.g, t.bcol.b) < 90 && t.seg > X(40)
            }
            if (ok) out += if (k.first * 100 + k.second <= b.first * 100 + b.second) k to b else b to k
        }
        log?.append("claw ropes: " + out.joinToString(" ") { (p, q) -> "c${p.first}r${p.second}-c${q.first}r${q.second}" } + "\n")
        return out.toList()
    }
}
