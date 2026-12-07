package com.mujie.jellybot

import kotlin.math.pow
import kotlin.math.sqrt

/**
 * v1.59: the game's fixed colour set. A jelly and a cube of the SAME game colour are drawn differently
 * (sky blue: jelly #1cb3fb, cube #059bd3), so comparing a jelly directly with the cube colours is fragile
 * (v1.57 matched the blue jellies to the cyan cubes). Instead every jelly is classified against the JELLY
 * references, every board cluster against the CUBE references, and the two are matched by family.
 *
 * Distances are CIE L*a*b* ΔE. For jellies the lightness term is down-weighted (kL = 0.35): jellies are shaded
 * (3D body, the Claw panel, the belt), which changes L* far more than the hue/chroma.
 * A colour is only classified when it is clearly closer to one family than to any other
 * (best < MAX and second ≥ 1.6 × best); otherwise the caller falls back to the old direct matching.
 *
 * References were collected from logs 20261130_084843, _091402 and _093448 (levels incl. L21).
 * Families with no jelly reference yet (tan, maroon, dark green) still classify cubes, so a known jelly is
 * never sent to them.
 */
object Palette {
    data class Lab(val l: Double, val a: Double, val b: Double)

    private class Fam(val name: String, val cube: List<String>, val jelly: List<String>)

    private fun hex(s: String) = Rgb(s.substring(1, 3).toInt(16), s.substring(3, 5).toInt(16), s.substring(5, 7).toInt(16))

    fun lab(c: Rgb): Lab {
        fun lin(u: Int): Double { val x = u / 255.0; return if (x > 0.04045) ((x + 0.055) / 1.055).pow(2.4) else x / 12.92 }
        val r = lin(c.r); val g = lin(c.g); val b = lin(c.b)
        val x = (0.4124 * r + 0.3576 * g + 0.1805 * b) / 0.95047
        val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
        val z = (0.0193 * r + 0.1192 * g + 0.9505 * b) / 1.08883
        fun f(t: Double) = if (t > 0.008856) Math.cbrt(t) else 7.787 * t + 16.0 / 116.0
        val fx = f(x); val fy = f(y); val fz = f(z)
        return Lab(116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz))
    }

    fun dist(p: Lab, q: Lab, kL: Double): Double {
        val dl = kL * (p.l - q.l); val da = p.a - q.a; val db = p.b - q.b
        return sqrt(dl * dl + da * da + db * db)
    }

    // name, cube references, jelly references. "slate" (#565874 cubes) is folded into the gray family:
    // its cubes are only ΔE 4 from gray; the direct matching inside the family tells the two clusters apart.
    private val fams = listOf(
        Fam("red", listOf("#ee0b09"), listOf("#ff0002")),
        Fam("white", listOf("#e8e8e8"), listOf("#ffffff")),
        Fam("brown", listOf("#8b3f2d"), listOf("#ab5843")),
        Fam("orange", listOf("#fb8407"), listOf("#ffa01b")),
        Fam("cream", listOf("#fdf2a8"), listOf("#fffda9")),
        Fam("green", listOf("#17ea13"), listOf("#27ff27")),
        Fam("cyan", listOf("#07f0fc"), listOf("#27efff")),
        Fam("sky", listOf("#059bd3"), listOf("#1cb3fb")),
        Fam("black", listOf("#262e32"), listOf("#313d47")),
        Fam("gray", listOf("#5f627e", "#565874"), listOf("#646891", "#464a73")),
        // v1.62: colours of L22 (log 101505)
        Fam("lightblue", listOf("#93b4f1"), listOf("#b7dbff")),
        Fam("pink", listOf("#ef919c"), listOf("#ffacac")),
        Fam("yellow", listOf("#fdec04"), listOf("#fff92c")),
        Fam("mauve", listOf("#683f47"), listOf("#7a4f56")),
        Fam("tan", listOf("#dfb57f"), emptyList()),
        Fam("maroon", listOf("#680003"), emptyList()),
        Fam("darkgreen", listOf("#13640d"), emptyList()),
        // v2.04 (log 080957, L57 alpaca belly): pale blue-grey, between white and lightblue. Jelly reference is the faded
        // second-row colour (front row not seen yet): check COLOUR CHECK / the trace on the next L57 log.
        Fam("paleblue", listOf("#a6bed5"), listOf("#cdd7e1")),
    ).map { f -> Triple(f.name, f.cube.map { lab(hex(it)) }, f.jelly.map { lab(hex(it)) }) }

    private const val MAX_JELLY = 25.0
    private const val MAX_CUBE = 20.0
    private const val MARGIN = 1.6

    private fun classify(c: Rgb, jelly: Boolean): String? {
        val p = lab(c)
        val kL = if (jelly) 0.35 else 1.0
        var best: String? = null; var bd = Double.MAX_VALUE
        var second = Double.MAX_VALUE
        for ((name, cubes, jellies) in fams) {
            val refs = if (jelly) jellies else cubes
            if (refs.isEmpty()) continue
            val d = refs.minOf { dist(p, it, kL) }
            if (d < bd) { if (best != null) second = minOf(second, bd); bd = d; best = name }
            else if (d < second) second = d
        }
        val max = if (jelly) MAX_JELLY else MAX_CUBE
        return if (best != null && bd < max && second >= MARGIN * bd) best else null
    }

    private val jellyCache = HashMap<Rgb, String?>()
    private val cubeCache = HashMap<Rgb, String?>()

    /** family of a jelly colour, or null when not clearly one of the known colours */
    fun jelly(c: Rgb): String? = cached(jellyCache, c, true)

    /** family of a board cluster colour, or null when not clearly one of the known colours */
    fun cube(c: Rgb): String? = cached(cubeCache, c, false)

    private fun cached(m: HashMap<Rgb, String?>, c: Rgb, jelly: Boolean): String? = synchronized(m) {
        if (m.containsKey(c)) return m[c]
        if (m.size > 4000) m.clear()          // belt colours vary frame to frame: keep the cache small
        val r = classify(c, jelly); m[c] = r; r
    }
}
