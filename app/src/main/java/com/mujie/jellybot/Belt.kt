package com.mujie.jellybot

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Geometry and tick simulation of the conveyor.
 *
 * Game rule (from the player): every tick a jelly fires once and moves one cell.
 * The belt path starts at the launcher (bottom-left), runs right along the bottom, up the right
 * side, left along the top and down the left side back to the launcher. While on a straight
 * part a jelly faces one board lane (a column on bottom/top, a row on right/left) and fires at
 * the first cube in that lane if it has the same colour.
 */
object Belt {
    /** path in 1080-wide screen units: x, y, cumulative length, segment (0 bottom,2 right,4 top,6 left, odd = corner) */
    val path: List<FloatArray> by lazy {
        val pts = ArrayList<FloatArray>()
        fun add(x: Double, y: Double, seg: Int) {
            val l = if (pts.isEmpty()) 0f else pts.last()[2] + hypot(x - pts.last()[0], y - pts.last()[1]).toFloat()
            pts += floatArrayOf(x.toFloat(), y.toFloat(), l, seg.toFloat())
        }
        fun line(x0: Double, y0: Double, x1: Double, y1: Double, seg: Int) {
            val n = (hypot(x1 - x0, y1 - y0) / 4).toInt().coerceAtLeast(1)
            for (i in 0..n) add(x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n, seg)
        }
        fun arc(cx: Double, cy: Double, r: Double, a0: Double, a1: Double, seg: Int) {
            val n = 48
            for (i in 1..n) { val a = Math.toRadians(a0 + (a1 - a0) * i / n); add(cx + r * cos(a), cy + r * sin(a), seg) }
        }
        line(170.0, 1325.0, 880.0, 1325.0, 0)
        arc(880.0, 1205.0, 120.0, 90.0, 0.0, 1)
        line(1000.0, 1205.0, 1000.0, 385.0, 2)
        arc(880.0, 385.0, 120.0, 0.0, -90.0, 3)
        line(880.0, 265.0, 200.0, 265.0, 4)
        arc(200.0, 385.0, 120.0, -90.0, -180.0, 5)
        line(80.0, 385.0, 80.0, 1120.0, 6)          // stops before the wooden return chute
        pts
    }
    val length get() = path.last()[2]

    /** point on the path at arc length l (1080 units) */
    fun at(l: Float): FloatArray {
        var lo = 0; var hi = path.size - 1
        while (lo < hi) { val m = (lo + hi) / 2; if (path[m][2] < l) lo = m + 1 else hi = m }
        return path[lo]
    }

    /**
     * Lane faced at each step (step = one cube pitch along the path).
     * Encoding: side*1000 + index (side 0 bottom→column, 1 right→row, 2 top→column, 3 left→row), -1 = none.
     */
    fun lanes(b: Board, scale: Float, yOff: Int): IntArray {
        val stepU = b.pitch / scale                         // pitch in 1080 units
        val n = floor(length / stepU).toInt()
        return IntArray(n) { i ->
            val p = at((i + 0.5f) * stepU)
            val sx = p[0] * scale; val sy = p[1] * scale + yOff
            when (p[3].toInt()) {
                0 -> laneCol(b, sx, 0)
                2 -> laneRow(b, sy, 1)
                4 -> laneCol(b, sx, 2)
                6 -> laneRow(b, sy, 3)
                else -> -1
            }
        }
    }
    private fun laneCol(b: Board, sx: Float, side: Int): Int { val c = floor((sx - b.ox) / b.pitch).toInt(); return if (c in 0 until b.cols) side * 1000 + c else -1 }
    private fun laneRow(b: Board, sy: Float, side: Int): Int { val r = floor((sy - b.oy) / b.pitch).toInt(); return if (r in 0 until b.rows) side * 1000 + r else -1 }

    /** first cube in a lane (seen from the belt side), or -1 */
    fun first(b: Board, grid: IntArray, lane: Int): Int {
        val side = lane / 1000; val i = lane % 1000; val C = b.cols; val R = b.rows
        when (side) {
            0 -> { var r = R - 1; while (r >= 0 && grid[r * C + i] < 0) r--; return if (r >= 0) r * C + i else -1 }
            1 -> { var c = C - 1; while (c >= 0 && grid[i * C + c] < 0) c--; return if (c >= 0) i * C + c else -1 }
            2 -> { var r = 0; while (r < R && grid[r * C + i] < 0) r++; return if (r < R) r * C + i else -1 }
            else -> { var c = 0; while (c < C && grid[i * C + c] < 0) c++; return if (c < C) i * C + c else -1 }
        }
    }

    /** A unit on the belt: one jelly or a linked group riding together. k = step index (negative = still queued at the launcher). */
    class Unit(var k: Int, val cl: IntArray, val ammo: IntArray, val tag: String) {
        var hits = 0; var returned = false; var vanished = false; var returnTick = -1
        fun copy() = Unit(k, cl, ammo.copyOf(), tag)
    }

    class Result(val overflowTick: Int, val maxHolder: Int, val units: List<Unit>, val grid: IntArray) {
        val overflow get() = overflowTick >= 0
    }

    /**
     * Tick simulation until every unit has vanished (all ammo used) or returned to the holder.
     * Units fire front-most first. A unit whose members all reach 0 ammo disappears at once;
     * a unit reaching the end of the path returns to the holder as a whole (needs size slots).
     */
    fun simulate(b: Board, grid0: IntArray, lanes: IntArray, units0: List<Unit>, holderSlots: Int, maxSlots: Int = 5): Result {
        val grid = grid0.copyOf()
        val units = units0.map { it.copy() }.toMutableList()
        val n = lanes.size
        var holder = holderSlots; var maxH = holder; var overflow = -1
        var t = 0
        while (units.any { !it.returned && !it.vanished } && t < n + 400) {
            for (u in units.filter { !it.returned && !it.vanished }.sortedByDescending { it.k }) {
                if (u.k in 0 until n) {
                    val lane = lanes[u.k]
                    if (lane >= 0) for (m in u.cl.indices) {
                        if (u.ammo[m] <= 0 || u.cl[m] < 0) continue
                        val idx = first(b, grid, lane)
                        if (idx >= 0 && grid[idx] == u.cl[m]) { grid[idx] = -1; u.ammo[m]--; u.hits++ }
                    }
                    if (u.ammo.all { it <= 0 } && u.cl.all { it >= 0 }) { u.vanished = true; continue }
                }
                u.k++
                if (u.k >= n) {
                    u.returned = true; u.returnTick = t
                    holder += u.cl.size
                    if (holder > maxH) maxH = holder
                    if (holder > maxSlots && overflow < 0) overflow = t
                }
            }
            t++
        }
        return Result(overflow, maxH, units, grid)
    }
}
