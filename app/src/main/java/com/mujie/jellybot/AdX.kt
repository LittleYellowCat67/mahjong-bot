package com.mujie.jellybot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * v1.63: finds an ad's close "X" in the screen corners from pixels alone (ads drawn in a WebView / video often have
 * no accessibility label). Pure Kotlin so it can be tested on the JVM.
 *
 * An X is: four equally bright (or equally dark) diagonal arms meeting in the middle, while the horizontal and
 * vertical lines through the same middle are background. A "+" (the game's buy-coins button), digits of a countdown,
 * ">>" arrows, text and photos fail at least one of these tests.
 */
object AdX {
    data class Hit(val x: Int, val y: Int, val r: Int, val score: Float, val contrast: Int)

    private fun lum(c: Int) = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000

    /** the only places an X is looked for (user's rule: corners only, never the middle of the screen) */
    fun corners(w: Int, h: Int): List<IntArray> {
        val s = w / 1080f
        val cw = (300 * s).toInt(); val ch = (330 * s).toInt()
        val top = (40 * s).toInt(); val bot = h - (25 * s).toInt()
        return listOf(
            intArrayOf(0, top, cw, top + ch), intArrayOf(w - cw, top, w, top + ch),            // top corners first
            intArrayOf(0, bot - ch, cw, bot), intArrayOf(w - cw, bot - ch, w, bot))
    }

    private val DIAG = arrayOf(intArrayOf(1, 1), intArrayOf(-1, 1), intArrayOf(1, -1), intArrayOf(-1, -1))
    private val AXIS = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
    private val ARM_T = floatArrayOf(0.25f, 0.42f, 0.58f, 0.75f)     // along a diagonal, in units of r
    private val AX_T = floatArrayOf(0.5f, 0.68f, 0.86f)              // along an axis (≥ 0.35 r away from the arms)

    /** score of an X of half-size r centred at (cx, cy); 0 = not an X */
    fun score(img: Img, cx: Int, cy: Int, r: Int): Pair<Float, Int> {
        val L = { x: Float, y: Float -> lum(img.c(x.roundToInt(), y.roundToInt())) }
        val d = 0.7071f * r
        val arm = FloatArray(4); var dMin = 255; var dMax = 0
        for (k in 0 until 4) {
            var sum = 0
            for (t in ARM_T) { val v = L(cx + DIAG[k][0] * t * d, cy + DIAG[k][1] * t * d); sum += v; if (v < dMin) dMin = v; if (v > dMax) dMax = v }
            arm[k] = sum / ARM_T.size.toFloat()
        }
        val ax = FloatArray(4); var aMin = 255; var aMax = 0
        for (k in 0 until 4) {
            var sum = 0
            for (t in AX_T) { val v = L(cx + AXIS[k][0] * t * r, cy + AXIS[k][1] * t * r); sum += v; if (v < aMin) aMin = v; if (v > aMax) aMax = v }
            ax[k] = sum / AX_T.size.toFloat()
        }
        val ld = arm.average().toFloat(); val lb = ax.average().toFloat()
        val c = ld - lb; val ac = abs(c)
        if (ac < 55f) return 0f to 0
        val sg = if (c > 0) 1f else -1f
        // every arm clearly stroke, every axis arm clearly background
        if (arm.any { sg * (it - lb) < 0.65f * ac }) return 0f to 0
        if (ax.any { abs(it - lb) > 0.28f * ac }) return 0f to 0
        // strokes even, background even
        if (dMax - dMin > 0.6f * ac || aMax - aMin > 0.6f * ac) return 0f to 0
        // the centre is stroke too (arms meet)
        if (sg * (L(cx.toFloat(), cy.toFloat()) - lb) < 0.6f * ac) return 0f to 0
        // the arms end: just past the tips is NOT stroke on at least 3 of 4 (a long diagonal stripe goes on)
        val tipT = 1.25f * d
        val ends = DIAG.count { dd -> sg * (L(cx + dd[0] * tipT, cy + dd[1] * tipT) - lb) < 0.5f * ac }
        if (ends < 3) return 0f to 0
        val spread = (dMax - dMin) + (aMax - aMin)
        return (ac - 0.5f * spread + 3f * ends) to ac.toInt()
    }

    /**
     * Best X in [regions] (default: the four corners). [avoid] = spots already tapped without effect.
     */
    fun find(img: Img, regions: List<IntArray> = corners(img.w, img.h), avoid: List<Pair<Int, Int>> = emptyList(), log: StringBuilder? = null): Hit? {
        val s = img.w / 1080f
        val radii = intArrayOf(11, 15, 20, 26, 33, 42).map { max(6, (it * s).roundToInt()) }
        val step = max(2, (3 * s).roundToInt())
        val near = (45 * s).toInt()
        var best: Hit? = null
        for (rg in regions) {
            var cy = rg[1]
            while (cy < rg[3]) {
                var cx = rg[0]
                while (cx < rg[2]) {
                    if (avoid.none { abs(it.first - cx) < near && abs(it.second - cy) < near }) {
                        val lc = lum(img.c(cx, cy))
                        for (r in radii) {
                            val m = (1.3f * r).toInt()
                            if (cx - m < 0 || cy - m < 0 || cx + m >= img.w || cy + m >= img.h) continue
                            // cheap pre-check: centre differs from a point on the axis
                            if (abs(lc - lum(img.c(cx + (0.68f * r).toInt(), cy))) < 45) continue
                            val (sc, con) = score(img, cx, cy, r)
                            if (sc > 0f && (best == null || sc > best.score)) best = Hit(cx, cy, r, sc, con)
                        }
                    }
                    cx += step
                }
                cy += step
            }
        }
        log?.append("adX: ${best?.let { "x=${it.x} y=${it.y} r=${it.r} score=%.0f contrast=${it.contrast}".format(it.score) } ?: "none"}\n")
        return best?.takeIf { it.score >= 50f }
    }
}
