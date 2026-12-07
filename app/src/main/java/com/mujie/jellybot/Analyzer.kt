package com.mujie.jellybot

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** ARGB pixel buffer — pure Kotlin so it can be unit tested on the JVM. */
class Img(val w: Int, val h: Int, val px: IntArray) {
    fun c(x: Int, y: Int): Int = px[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
}

data class Rgb(val r: Int, val g: Int, val b: Int) {
    val hue: Float; val sat: Float; val v: Float
    init {
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        v = mx / 255f
        sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
        hue = if (mx == mn) 0f else {
            val d = (mx - mn).toFloat()
            val hh = when (mx) {
                r -> ((g - b) / d) % 6f
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            } * 60f
            if (hh < 0) hh + 360f else hh
        }
    }
    val chromatic get() = sat >= 0.25f && v >= 0.30f
    fun dist(o: Rgb) = abs(r - o.r) + abs(g - o.g) + abs(b - o.b)
    fun dist(c: Int) = abs(r - ((c shr 16) and 255)) + abs(g - ((c shr 8) and 255)) + abs(b - (c and 255))
    override fun toString() = "#%02x%02x%02x".format(r, g, b)

    companion object {
        fun of(c: Int) = Rgb((c shr 16) and 255, (c shr 8) and 255, c and 255)
        fun hueDiff(a: Float, b: Float): Float { val d = abs(a - b) % 360f; return if (d > 180f) 360f - d else d }
    }
}

enum class Screen { GAME, WIN, DIM, UNKNOWN, PAUSE, QUIT_CONFIRM, LEVEL_START, OUT_OF_SPACE, CLAW, MENU, POPUP }

class Jelly(
    val inHolder: Boolean, val index: Int, val x: Int, val y: Int, val color: Rgb,
    var ammo: Int? = null, var cluster: Int = -1
) {
    /** jellies tied to this one by a rope (連體嬰 / 三胞胎 chains) */
    val links = ArrayList<Jelly>()
    /** deck row: 0 = front (tappable), 1 = second row */
    var row: Int = 0
    /** bit pattern of the printed number (cache key for OCR, change detection) */
    var numSig: String = ""
    /** ice block (not a jelly): remaining counter, or null for a normal jelly. Ice can't be tapped;
     *  it ticks down when a jelly next to it is launched while it is at the front, or when it moves forward */
    var ice: Int? = null
    /** roped to a jelly we can't see (the rope runs on behind the jelly in the next row): can't be launched yet */
    var hiddenLink = false
    /** v1.91: second-row jelly whose rope goes on down the same column (a same-column chain longer than the 2 rows seen) */
    var deeperChain = false
    /** v1.75: a smaller jelly in the revive row (復活區) above the holder. User 11/30: tapping it sends it onto the
     *  belt (takes a seat like any jelly); one roped to a holder jelly leaves together with it (2 seats). It does
     *  not take a holder slot while it waits there; when it comes back it lands in the holder like any jelly. */
    var revive = false
    /** v1.63: covered by a cloth with a "?" (披著布的果凍): colour and number unknown until it reaches the front,
     *  where the cloth comes off. Treated like the jelly inside melting ice: an unknown jelly. */
    var cloth = false
    /** v1.65: a firework rocket (煙火, L27) in the deck: no colour, no ammo; tapped at the front it flies off and
     *  blows up a small random patch of the board (user: don't count on what it hits). Never goes to the holder. */
    var firework = false
    /** v1.72: a rainbow drop (彩色水滴, L30). User: thrown onto the belt it spits out cubes of whatever colour is in
     *  front of it; "just throw it like the rocket", may have special uses later. Handled like a firework
     *  (firework = true as well: the planner and the level memory treat it as a special item, not a jelly), but it
     *  rides the belt, so it is only thrown when the belt has a free seat. */
    var rainbow = false
    /** v1.89: a pair of scissors (剪刀, L45) in the deck. At the front it goes out BY ITSELF and cuts the net of its
     *  colour (user 12/01). Never tapped, no ammo, never a jelly. [color] = handle colour. */
    var scissors = false
    var scColor: Rgb? = null
    val key get() = "${if (inHolder) "H" else if (revive) "R" else "D$row"}$index"
    override fun toString() = "$key($x,$y)$color a=${ammo ?: "?"} cl=$cluster${ice?.let { " ❄$it" } ?: ""}${if (cloth) " 🧺cloth" else ""}${if (rainbow) " 🌈rainbow" else if (firework) " 🎆firework" else if (scissors) " ✂scissors" else ""}${if (hiddenLink) " ⛓?" else ""}${if (links.isEmpty()) "" else " ⛓" + links.joinToString(",") { it.key }}"
}

/** a jelly riding the belt: position along the path (1080 units), colour, ammo if readable */
class BeltJelly(val pos: Float, val x: Int, val y: Int, val color: Rgb, var ammo: Int?, var cluster: Int = -1, val run: Int = 0) {
    override fun toString() = "@${pos.toInt()}$color a=${ammo ?: "?"} cl=$cluster r$run"
}

/** v1.89: a netted cube: it stops shots like any cube but no jelly can hit it until the net is cut */
const val NET = 900

class Board(
    val cols: Int, val rows: Int, val cells: IntArray,
    val clusters: List<Rgb>, val counts: IntArray,
    val ox: Float, val oy: Float, val pitch: Float
) {
    fun at(r: Int, c: Int) = cells[r * cols + c]
    val total get() = cells.count { it >= 0 }
    /** v1.89 nets: cube colour under a net (cells[i] is NET there), net index per cell (-1 = none), net colours */
    var netOrig = IntArray(0); var netOf = IntArray(0); var nets: List<Rgb> = emptyList()
    fun ascii(): String {
        val sb = StringBuilder()
        for (r in 0 until rows) {
            for (c in 0 until cols) { val v = at(r, c); sb.append(if (v < 0) '.' else if (v >= NET) ('0' + (netOf.getOrNull(r * cols + c) ?: 0).coerceIn(0, 9)) else ('A' + v)) }
            sb.append('\n')
        }
        return sb.toString()
    }
}

class Analysis(
    val screen: Screen,
    val board: Board?,
    val holder: Array<Jelly?>,
    val deck: List<Jelly>,          // front row (tappable)
    val deck2: List<Jelly>,         // second row (not tappable, used for links/lookahead)
    val conveyor: List<Rgb>,
    val tap: Pair<Int, Int>?,
    var log: String,
    val conveyorClusters: List<Int> = emptyList(),
    /** second button on popups (PAUSE: red Quit) */
    val tap2: Pair<Int, Int>? = null
) {
    /** jellies currently on the belt; set from the n/5 counter when OCR can read it, else from the track scan */
    var beltCount: Int = conveyor.size
    var beltFromCounter = false
    var beltCap: Int = 5
    /** home menu: number of lives shown in the heart (null if unreadable) */
    var lives: Int? = null
    /** v2.01: Out of lives popup — left part of the yellow "Watch +1" (ad for a life) button, when it is there */
    var lifeAd: Pair<Int, Int>? = null
    var lifeAdLoading = false
    /** v1.90: level difficulty from the "Level N" banner colour: 0 normal (blue), 1 Hard (red), 2 Super Hard (purple), -1 unknown */
    var levelTier = -1
    /** Claw view: the whole deck, columns left→right, rows front→back (colour, ammo) */
    var clawCols: List<Pair<Int, List<Pair<Rgb, Int?>>>> = emptyList()
    /** ropes seen in the Claw view: (column index in clawCols, row) pairs; rows may be deeper than shown */
    var clawRopes: List<Pair<Pair<Int, Int>, Pair<Int, Int>>> = emptyList()
    /**
     * v2.32: the Claw view is fully shown (not still opening). Log 20261207 14:20:24: read 313 ms after the tap the view was
     * mid-animation (red X share 0.47 instead of 0.65), every colour came out darker (yellow #ffff2f as #e3a50d, which matches
     * the ORANGE cubes), not one number could be read and a phantom rope was traced; all of it went into the level memory.
     */
    var clawSettled = true
    var belt: List<BeltJelly> = emptyList()
    /** v1.75: the revive row (復活區), left -> right */
    var revive: List<Jelly> = emptyList()
    var scale = 1f
    var yOff = 0
}

/**
 * Screen analyzer for Jelly Busters. Layout constants are measured on a 1080x2400 screen
 * and scaled by width.
 */
class Analyzer(private val yOffset: Int = 0) {
    companion object {
        val HOLDER_X = intArrayOf(165, 352, 540, 728, 916)
        const val HOLDER_Y = 1640
        const val HOLDER_SAMPLE_Y = 1693
        val SLOT_RGB = Rgb(0xf8, 0xb5, 0x63)
        const val DECK_Y = 1850
        const val DECK_SAMPLE_Y = 1905
        const val DECK2_Y = 2040
        const val DECK2_SAMPLE_Y = 2075
        /** v1.75 revive row (log 141911): small jellies, slots at x = 228 + 144 k (k = 0..5 on screen), centre y ≈ 1485 */
        const val REVIVE_Y = 1485; const val REVIVE_X0 = 228; const val REVIVE_DX = 144; const val REVIVE_K = 0.77f
        const val BX0 = 150; const val BY0 = 355; const val BX1 = 930; const val BY1 = 1255
        /** counter "n/5" box */
        val COUNTER = intArrayOf(35, 1392, 175, 1468)
        /** v2.32: red share of the Claw view's X when fully shown (0.63–0.65 settled, 0.41–0.54 while opening) */
        const val CLAW_X_SETTLED = 0.55f
    }

    private var s = 1f
    private var counter: Pair<Int, Int>? = null
    fun X(v: Int) = (v * s).roundToInt()
    fun Y(v: Int) = (v * s).roundToInt() + yOffset

    // ---- grid cache (pitch/phase does not change within a level)
    private var gPx = 0f; private var gPhx = 0f; private var gPy = 0f; private var gPhy = 0f
    private var gFrames = 0
    /**
     * v1.63: a cloth-covered jelly (L25). Measured on log 105553: the "?" is a SOLID dark stroke (a dark pixel whose
     * 4 neighbours 4 px away are dark too: 18 % of the box) on a light grey cloth (56 % light). Numbers on jellies are
     * white with thin dark outlines (≤ 2 % thick-dark); dark jellies (black, mauve) are thick-dark but have < 25 % light.
     */
    fun isCloth(img: Img, cx: Int, cy: Int): Boolean {
        fun dark(x: Int, y: Int): Boolean {
            if (x !in 0 until img.w || y !in 0 until img.h) return false
            val c = img.c(x, y); val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            return mx < 110 && mx - mn < 60
        }
        val d = X(4).coerceAtLeast(1)
        var n = 0; var thick = 0; var light = 0
        for (y in cy - X(70) until cy + X(10)) for (x in cx - X(32) until cx + X(32)) {
            if (x !in 0 until img.w || y !in 0 until img.h) continue
            n++
            if (dark(x, y) && dark(x + d, y) && dark(x - d, y) && dark(x, y + d) && dark(x, y - d)) thick++
            val c = img.c(x, y); val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            if (min(r, min(g, b)) > 185 && max(r, max(g, b)) - min(r, min(g, b)) < 45) light++
        }
        return n > 0 && thick >= n * 0.06f && light >= n * 0.35f
    }

    /**
     * v1.65: a firework rocket (log 115221, L27). Measured on all deck/deck2 jellies of three logs:
     *  red cone (cx±20, cy−70…cy−30): rocket 0.96, red jellies 0.54–0.88, others 0;
     *  red in the body (cx±20, cy…cy+40): rocket 0.00, red jellies ≥ 0.20;
     *  floor grey beside the body (|dx| 42–58, cy…cy+40): rocket 0.72, cloth ~0.30, jellies 0.
     */
    /** v1.90: banner hue (L45 blue 210–225°, L44/L47 Hard red ~345°, L42 Super Hard purple ~255°) */
    fun bannerTier(img: Img): Int {
        var red = 0; var purple = 0; var blue = 0
        var y = Y(120)
        while (y < Y(200)) {
            var x = X(420)
            while (x < X(660)) {
                val q = Rgb.of(img.c(x, y))
                if (q.sat > 0.5f && q.v > 0.4f) when {
                    q.hue >= 330f || q.hue <= 15f -> red++
                    q.hue in 245f..290f -> purple++
                    q.hue in 195f..240f -> blue++
                }
                x += X(3).coerceAtLeast(1)
            }
            y += Y(3).coerceAtLeast(1)
        }
        val mx = maxOf(red, purple, blue)
        if (mx < 200) return -1
        return when (mx) { purple -> 2; red -> 1; else -> 0 }
    }

    fun isScissors(img: Img, cx: Int, cy: Int): Boolean {
        var n = 0; var k = 0; var hand = 0; val st = X(2).coerceAtLeast(1); val R = X(70)
        var y = cy - R
        while (y < cy + R) {
            var x = cx - R
            while (x < cx + R) {
                if (x in 0 until img.w && y in 0 until img.h) {
                    n++; val q = Rgb.of(img.c(x, y))
                    // blades: light blue-grey, darker and more tinted than a cloth (#dde6fc), lighter than slate jellies
                    if (q.b - q.r > 30 && q.v in 0.70f..0.93f && q.sat in 0.15f..0.4f && q.hue in 200f..260f) k++
                    if (q.sat > 0.55f && q.v > 0.45f) hand++
                }
                x += st
            }
            y += st
        }
        // (L45 scissors 11 %, slate jelly 6 %, cloth 1 %) + coloured handles
        return n > 0 && k >= n * 0.08f && hand >= n * 0.08f
    }
    /** the handles' colour: median of the saturated pixels around the scissors */
    private fun scissorsColour(img: Img, cx: Int, cy: Int): Rgb? {
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        val st = X(2).coerceAtLeast(1); val R = X(75)
        var y = cy - R
        while (y < cy + R) {
            var x = cx - R
            while (x < cx + R) {
                val q = Rgb.of(img.c(x, y))
                if (q.sat > 0.55f && q.v > 0.45f) { rs += q.r; gs += q.g; bs += q.b }
                x += st
            }
            y += st
        }
        if (rs.size < 20) return null
        rs.sort(); gs.sort(); bs.sort()
        return Rgb(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
    }

    fun isFirework(img: Img, cx: Int, cy: Int): Boolean {
        fun frac(x0: Int, x1: Int, y0: Int, y1: Int, f: (Rgb) -> Boolean): Float {
            var n = 0; var k = 0; val st = X(2).coerceAtLeast(1)
            for (y in y0 until y1 step st) for (x in x0 until x1 step st) { if (x !in 0 until img.w || y !in 0 until img.h) continue; n++; if (f(Rgb.of(img.c(x, y)))) k++ }
            return if (n == 0) 0f else k.toFloat() / n
        }
        val red = { c: Rgb -> (c.hue <= 15f || c.hue >= 345f) && c.sat > 0.5f && c.v > 0.45f }
        val grey = { c: Rgb -> c.sat < 0.18f && c.v > 0.4f && c.v < 0.85f }
        val cone = frac(cx - X(20), cx + X(20), cy - X(70), cy - X(30), red)
        if (cone < 0.5f) return false
        val body = frac(cx - X(20), cx + X(20), cy, cy + X(40), red)
        if (body > 0.1f) return false
        val side = (frac(cx - X(58), cx - X(42), cy, cy + X(40), grey) + frac(cx + X(42), cx + X(58), cy, cy + X(40), grey)) / 2
        return side >= 0.5f
    }

    private fun isIce(img: Img, cx: Int, cy: Int): Boolean {
        var teal = 0; var light = 0; var n = 0
        val st = X(3).coerceAtLeast(1)
        for (yy in cy - X(55)..cy + X(45) step st) for (xx in cx - X(65)..cx + X(65) step st) {
            if (xx !in 0 until img.w || yy !in 0 until img.h) continue
            val c = img.c(xx, yy); n++
            if (Digits.isIceTeal(c)) teal++
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            if (b > 195 && g > 160 && b - r > 25 && r < 235) light++
        }
        return n > 0 && teal >= n * 0.025f && light >= n * 0.30f
    }

    // ------------------------------------------------------------ fast path (no full analysis)
    /** colours of the 5 holder slots, null = empty slot. ~1 ms. */
    fun quickHolder(img: Img): Array<Rgb?> = Array(5) { i ->
        val c = patch(img, X(HOLDER_X[i]), Y(HOLDER_SAMPLE_Y), X(14))
        if (slotEmpty(img, i, c) || c.dist(SLOT_RGB) < 12) null else c
    }

    /**
     * v1.64: an empty holder slot. The colour test alone took CREAM jellies (#f7c384) for the empty slot (#f8b563):
     * in logs 105553 / 110946 cream jellies sat in the holder unseen for whole levels and filled it up (Out of Space).
     * An empty slot is a plain rounded square without a single dark pixel (measured 0.000 on every empty slot);
     * a jelly has a dark outline and an outlined number (cream: 8–13 % dark pixels).
     */
    fun slotEmpty(img: Img, i: Int, c: Rgb = patch(img, X(HOLDER_X[i]), Y(HOLDER_SAMPLE_Y), X(14))): Boolean {
        if (!(c.hue in 20f..42f && c.sat in 0.40f..0.72f && c.v > 0.80f)) return false
        val st = X(3).coerceAtLeast(1)
        var n = 0; var dark = 0
        val cx = X(HOLDER_X[i])
        for (y in Y(1595) until Y(1705) step st) for (x in cx - X(50) until cx + X(50) step st) {
            val p = img.c(x, y); n++
            if (max((p shr 16) and 255, max((p shr 8) and 255, p and 255)) < 90) dark++
        }
        return dark < n * 0.03f
    }

    /** looks like the playing screen (grey floor, not dimmed by a popup) */
    fun quickIsGame(img: Img): Boolean {
        val probes = listOf(patch(img, X(420), Y(1490), 8), patch(img, X(220), Y(1510), 8), patch(img, X(860), Y(1240), 6),
            patch(img, X(640), Y(1480), 8), patch(img, X(1030), Y(1500), 6), patch(img, X(60), Y(1560), 6), patch(img, X(540), Y(1240), 6))
        val v = probes.map { it.v }.sorted()[3]; val sat = probes.map { it.sat }.sorted()[3]
        // the Claw view's light-blue panel sits right above the holder: not the plain game screen
        val isLB = { c: Rgb -> c.hue in 185f..215f && c.sat > 0.35f && c.v > 0.8f }
        if (frac(img, X(150), Y(1200), X(950), Y(1380), isLB) > 0.3f) return false
        if (v in 0.33f..0.8f && sat < 0.25f) return true
        // v2.05: probes covered by the revive row / belt jellies -> the belt counter decides
        return v >= 0.33f && counterOk(Digits.readCounter(img, counterBox()))
    }

    /**
     * v1.72: rainbow drop (log 135414, L30). Saturated pixels (sat > .45, v > .45) in (cx±45, cy−40…cy+50), share
     * per 60° hue bin [0-60, 60-120, 120-180, 180-240, 240-300, 300-360]:
     *   drop     .51 .18 .12 .12 .00 .07  (screen_now and both frames)
     *   jellies  one bin ≥ .72 (yellow .72/.28, dark red .50/.00/…/.50, cyan .95 + .05)
     *   rocket   .07 .00 .00 .00 .57 .36  (red cone + purple stripes, no green/blue)
     * Rule: yellow-green ≥ .08, green-cyan ≥ .06, cyan-blue ≥ .06, no bin above .70, ≥ 25 % of the box saturated.
     */
    fun isRainbow(img: Img, cx: Int, cy: Int): Boolean {
        val bins = IntArray(6); var n = 0; var tot = 0
        val st = X(3).coerceAtLeast(1)
        var y = cy - X(40)
        while (y < cy + X(50)) {
            var x = cx - X(45)
            while (x < cx + X(45)) {
                val c = img.c(x, y)
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                tot++
                if (mx > 115 && (mx - mn) > 0.45f * mx) {
                    val d = (mx - mn).toFloat()
                    var h = when (mx) { r -> 60f * ((g - b) / d); g -> 60f * ((b - r) / d) + 120f; else -> 60f * ((r - g) / d) + 240f }
                    if (h < 0) h += 360f
                    bins[(h / 60f).toInt().coerceIn(0, 5)]++; n++
                }
                x += st
            }
            y += st
        }
        if (tot == 0 || n < tot / 4) return false
        val f = bins.map { it.toFloat() / n }
        return f[1] >= 0.08f && f[2] >= 0.06f && f[3] >= 0.06f && f.max() <= 0.70f
    }

    /** "Out of lives" popup: a big red heart on the left of the panel */
    private fun outOfLives(img: Img): Boolean {
        val isRed = { c: Rgb -> (c.hue >= 345f || c.hue <= 10f) && c.sat > 0.7f && c.v > 0.75f }
        return frac(img, X(200), Y(700), X(470), Y(930), isRed) > 0.55f
    }

    /**
     * v2.01 (user 12/02): the Out of lives popup has a yellow "Watch ▶ +1" button (left) and a green "Refill 800 +5"
     * (right, coins: never). We tap the LEFT part of the yellow button (x ≈ 200), so a popup that only shows the
     * centred green Refill can't be hit; and only when that spot really is yellow.
     */
    private fun markOutOfLives(img: Img, p: Analysis, log: StringBuilder) {
        if (!outOfLives(img)) return
        p.lives = 0
        val yellow = { c: Rgb -> c.hue in 28f..58f && c.sat > 0.55f && c.v > 0.8f }
        val green = { c: Rgb -> c.hue in 85f..150f && c.sat > 0.5f && c.v > 0.5f }
        val fy = frac(img, X(140), Y(1190), X(300), Y(1390), yellow)
        val fg = frac(img, X(140), Y(1190), X(300), Y(1390), green)
        // v2.11 (log 095547): after a tap the button shows a loading spinner instead of "Watch ▶ +1" (no red +1 heart)
        val red = { c: Rgb -> (c.hue >= 345f || c.hue <= 12f) && c.sat > 0.6f && c.v > 0.6f }
        val heart = frac(img, X(380), Y(1220), X(490), Y(1340), red)
        if (fy > 0.35f && fg < 0.05f) { if (heart > 0.12f) p.lifeAd = X(200) to Y(1290) else p.lifeAdLoading = true }
        val line = "popup: OUT OF LIVES (watch button yellow=%.2f green=%.2f +1 heart=%.2f -> ${p.lifeAd ?: if (p.lifeAdLoading) "ad loading" else "no ad button"})\n".format(fy, fg, heart)
        log.append(line); p.log += line
    }

    /** new level / restart: forget the grid AND the remembered cubes */
    fun resetGrid() { gPx = 0f; gFrames = 0; resetCells(); stickyRope.clear(); reviveSeen.fill(null) }

    /**
     * v1.72: front jellies whose rope was seen going to a deeper partner (column x/40 -> colour, ammo). Log 135414:
     * D00 cyan 20 had "rope passes behind D10 to a deeper jelly"; then D10 turned into a cloth jelly whose cloth
     * covers the rope, the rope was no longer seen and D00 got tapped 4 times (硬拉). The partner can't leave before
     * D00 does, so the rope is still there: keep D00 blocked until it leaves the front or a visible link replaces it.
     */
    private val stickyRope = HashMap<Int, Pair<Rgb, Int?>>()
    /** same level, grid looked wrong (model mismatch, tutorial dim): re-measure pitch/phase, keep the cubes */
    // (re-measure on the next read, but keep the known pitch as reference: a sparse late board can't move it >6 %)
    fun resetPitch() { if (gPx > 0f) gFrames = 40 else gFrames = 0 }

    // ---- v1.71 board memory. Cubes NEVER appear and never change colour inside a level; they only get cleared.
    // Log 131755: the bot's own overlay pill (y≈290–370) was read as a row of dark cubes and a belt jelly's shot
    // (a cyan beam below the board) as a column of cubes -> the grid grew to 33x39 / 33x35 with origin y=357.
    // Cells hidden by a belt jelly read as EMPTY -> the cube count jumped 713..733.
    // Now: the first 2 reads of a level establish the cube set (colour fixed at first sight); afterwards a visible
    // cell can only go cube -> empty (2 empty reads in a row), occluded cells keep their state, and anything that
    // shows up where no cube was is ignored. The overlay rectangle is masked out completely.
    /** screen rectangles to ignore (x0, y0, x1, y1): the bot's own overlay window. Set by BotService. */
    @Volatile var mask: List<IntArray> = emptyList()
    /** v1.72: a look at a frame that may not be the game (ad check): report the remembered board, change nothing */
    var boardFrozen = false
    private var mAx = 0f; private var mAy = 0f
    private val mCube = HashMap<Long, Rgb>()
    private val mEver = HashSet<Long>()
    private val mPending = HashSet<Long>()
    private val mEmpty = HashMap<Long, Int>()
    private var mReads = 0
    private var mRejectStreak = 0
    private var mSettled = false; private var mPrevVisible = -1
    private fun resetCells() { recheck.clear(); mCube.clear(); mEver.clear(); mPending.clear(); mEmpty.clear(); mReads = 0; mRejectStreak = 0; mAx = 0f; mAy = 0f; mSettled = false; mPrevVisible = -1 }
    private fun key(kr: Int, kc: Int) = (kr + 1000L) * 4000L + (kc + 1000L)

    /**
     * v2.11 (refactor R2, "board memory repairs itself"; log 095547 L59: black jellies predicted to hit 1 "black" cube
     * inside the purple outline, hit nothing, 6×): the board memory keeps the colour first seen. Cubes a launch was
     * predicted to hit but didn't are read again on the next frame; a clearly different live colour replaces the stored one.
     */
    private val recheck = HashMap<Long, Int>()
    private val recoloured = ArrayList<String>()
    private val rechecked = ArrayList<String>()
    fun recheckCells(cells: List<Pair<Float, Float>>) {
        if (lastPx <= 0f || mAx == 0f) return
        for ((x, y) in cells) recheck[key(((y - mAy) / lastPy).roundToInt(), ((x - mAx) / lastPx).roundToInt())] = 1
    }

    private fun patch(img: Img, cx: Int, cy: Int, rad: Int, step: Int = 2, skipBright: Boolean = false): Rgb {
        val n = ((2 * rad) / step + 1).let { it * it }
        val rs = IntArray(n); val gs = IntArray(n); val bs = IntArray(n); var k = 0
        var y = cy - rad
        while (y <= cy + rad) {
            var x = cx - rad
            while (x <= cx + rad) {
                val c = img.c(x, y)
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                if (!(skipBright && r > 235 && g > 235 && b > 235) && k < n) { rs[k] = r; gs[k] = g; bs[k] = b; k++ }
                x += step
            }
            y += step
        }
        if (k == 0) return Rgb(255, 255, 255)
        rs.sort(0, k); gs.sort(0, k); bs.sort(0, k)
        return Rgb(rs[k / 2], gs[k / 2], bs[k / 2])
    }

    /** v1.78: the "Super Hard" Play button (hue ~256; the menu's blue background is 200–235) */
    private val isPurple = { c: Rgb -> c.hue in 245f..290f && c.sat > 0.55f && c.v > 0.55f }

    fun analyze(img: Img): Analysis {
        s = img.w / 1080f
        counter = null
        val log = StringBuilder()
        log.append("frame ${img.w}x${img.h}\n")

        // ---- WIN screen: green button + blue "Next unlock" panel
        val green = frac(img, X(300), Y(1950), X(780), Y(2150)) { it.hue in 85f..145f && it.sat > 0.55f && it.v > 0.55f }
        val blue = frac(img, X(100), Y(1580), X(980), Y(1800)) { it.hue in 210f..250f && it.sat > 0.45f && it.v > 0.45f }
        if (green > 0.25f && blue > 0.25f) {
            log.append("green=%.2f blue=%.2f\n".format(green, blue))
            val c = centroid(img, X(300), Y(1950), X(780), Y(2150)) { it.hue in 85f..145f && it.sat > 0.55f && it.v > 0.55f }
            // v1.89: blue "Claim x2 ▶" (watch an ad for double coins) right of the green "Claim" (user 12/01: always take it)
            val x2 = frac(img, X(620), Y(1980), X(1010), Y(2130)) { it.hue in 195f..235f && it.sat > 0.5f && it.v > 0.55f }
            log.append("claimX2 blue=%.2f\n".format(x2))
            val t2 = if (x2 > 0.35f) centroid(img, X(620), Y(1980), X(1010), Y(2130)) { it.hue in 195f..235f && it.sat > 0.5f && it.v > 0.55f } else null
            return Analysis(Screen.WIN, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), c, log.toString(), tap2 = t2)
        }

        // ---- home menu: big "Play" button on a blue background. Green on normal levels; v1.74: RED on "Hard" levels
        // (L31, user screenshot 11/30: button #f7385a / #cb213c, red share .76, green 0)
        run {
            val isG = { c: Rgb -> c.hue in 85f..145f && c.sat > 0.55f && c.v > 0.55f }
            val isRp = { c: Rgb -> (c.hue >= 335f || c.hue <= 15f) && c.sat > 0.55f && c.v > 0.55f }
            val isB = { c: Rgb -> c.hue in 200f..235f && c.sat > 0.5f && c.v > 0.6f }
            val playG = frac(img, X(300), Y(1790), X(780), Y(1960), isG)
            val playR = frac(img, X(300), Y(1790), X(780), Y(1960), isRp)
            // v1.78: PURPLE on "Super Hard" levels (L34, user screenshot 11/30: #844fff / #7c4bff, hue ~256, share .84)
            val playP = frac(img, X(300), Y(1790), X(780), Y(1960), isPurple)
            // v2.18 (user screenshot 12/02): more event icons on the left -> blue share 0.52 (< 0.6) and the home menu read
            // as UNKNOWN. Take the best of three background strips (left, right below the icons, left above Play).
            val blueL = maxOf(frac(img, X(0), Y(300), X(180), Y(1500), isB),
                frac(img, X(900), Y(1300), X(1080), Y(1750), isB),
                frac(img, X(0), Y(1500), X(300), Y(1760), isB))
            if ((playG > 0.5f || playR > 0.5f || playP > 0.5f) && blueL > 0.6f) {
                log.append("menu playG=%.2f playR=%.2f playP=%.2f blue=%.2f\n".format(playG, playR, playP, blueL))
                val pick = if (playG >= playR && playG >= playP) isG else if (playR >= playP) isRp else isPurple
                val a = Analysis(Screen.MENU, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    centroid(img, X(300), Y(1790), X(780), Y(1960), pick), log.toString())
                // lives: white digit(s) inside the red heart
                val cs = Digits.components(img, X(515), Y(165), X(600), Y(258), false, s)
                val txt = cs.joinToString("") { Digits.classify(it).first.toString() }
                a.lives = txt.toIntOrNull()
                return a
            }
        }

        // ---- Claw view (booster): light-blue "Claw" panel + red X; shows the whole deck
        run {
            val isLB = { c: Rgb -> c.hue in 185f..215f && c.sat > 0.35f && c.v > 0.8f }
            val isR = { c: Rgb -> (c.hue >= 345f || c.hue <= 12f) && c.sat > 0.6f && c.v > 0.6f }
            val panel = frac(img, X(150), Y(1200), X(950), Y(1380), isLB)
            val xr = frac(img, X(930), Y(1070), X(1030), Y(1170), isR)
            if (panel > 0.45f && xr > 0.4f) {
                log.append("claw view panel=%.2f x=%.2f\n".format(panel, xr))
                // columns sit on the same x grid as the deck (2–4 columns, 188 px apart)
                val bg0 = patch(img, X(60), Y(1545 + 55), 6)
                val xs = intArrayOf(259, 352, 447, 540, 634, 728, 822).filter { patch(img, X(it), Y(1545 + 55), X(10)).dist(bg0) > 70 }
                val colsX = xs.filter { x -> xs.any { o -> kotlin.math.abs(o - x) in 150..230 } || xs.size == 1 }
                val cols = colsX.map { x0 ->
                    val jx = X(x0)
                    val rows = ArrayList<Pair<Rgb, Int?>>()
                    var k = 0
                    while (true) {
                        val ry = 1545 + 190 * k
                        if (Y(ry + 70) >= img.h - X(20)) break
                        val c = patch(img, jx, Y(ry + 55), X(12))
                        val bgc = patch(img, X(60), Y(ry + 55), 6)
                        if (c.dist(bgc) < 60) break
                        val iceN = if (isIce(img, jx, Y(ry))) Digits.readIce(img, jx, Y(ry), null) else null
                        rows += c to (if (iceN != null) -1 else Digits.readJelly(img, jx, Y(ry), false, log))   // -1 = ice block
                        k++
                    }
                    jx to (rows as List<Pair<Rgb, Int?>>)
                }
                log.append("claw deck: " + cols.joinToString(" | ") { (x, r) -> "x$x " + r.joinToString(",") { "${it.first}:${it.second ?: "?"}" } } + "\n")
                // v2.32: settled = the X has its full size and most numbers can be read (mid-animation: 0 of 20 read)
                val entries = cols.sumOf { (_, r) -> r.count { it.second != -1 } }
                val read = cols.sumOf { (_, r) -> r.count { it.second != null && it.second != -1 } }
                val settled = xr >= CLAW_X_SETTLED && (entries == 0 || read * 2 >= entries)
                log.append("claw view settled=$settled (x=%.2f, numbers read $read/$entries)\n".format(xr))
                return Analysis(Screen.CLAW, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, log.toString(),
                    tap2 = centroid(img, X(930), Y(1070), X(1030), Y(1170), isR)).also { an ->
                    an.clawSettled = settled
                    an.clawCols = cols
                    // ropes between deck jellies (also to partners deeper than the view)
                    val cells = cols.flatMapIndexed { ci, (x, rows) -> rows.mapIndexed { r, (c, _) -> Ropes.Cell(ci, r, x, Y(1545 + 188 * r), c) } }
                    an.clawRopes = try { Ropes.trace(img, cells, cols.map { it.first }, Y(1545), X(188), s, log) } catch (e: Throwable) { emptyList() }
                    an.log = log.toString()
                }
            }
        }

        // ---- popups (pause menu / quit confirm / level start): dimmed screen edge + coloured buttons
        val edge = listOf(patch(img, X(14), Y(1500), 6), patch(img, X(14), Y(2000), 6), patch(img, X(1066), Y(1000), 6)).map { it.v }.sorted()[1]
        if (edge < 0.3f) {
            val isG = { c: Rgb -> c.hue in 85f..145f && c.sat > 0.55f && c.v > 0.55f }
            val isR = { c: Rgb -> (c.hue >= 345f || c.hue <= 12f) && c.sat > 0.6f && c.v > 0.6f }
            val pauseG = frac(img, X(220), Y(1160), X(860), Y(1290), isG)
            val pauseR = frac(img, X(220), Y(1370), X(860), Y(1500), isR)
            val quitR = frac(img, X(260), Y(1260), X(820), Y(1430), isR)
            val startG = frac(img, X(300), Y(1550), X(780), Y(1740), isG)
            log.append("popup pauseG=%.2f pauseR=%.2f quitR=%.2f startG=%.2f\n".format(pauseG, pauseR, quitR, startG))
            val playOnG = frac(img, X(250), Y(1260), X(830), Y(1430), isG)
            val xRed = frac(img, X(930), Y(400), X(1060), Y(560), isR)
            log.append("popup playOnG=%.2f xRed=%.2f\n".format(playOnG, xRed))
            // newer layout: yellow "Play On (ad)" + green "Play On 800" side by side -> only half of the strip is green
            val playOnY = frac(img, X(100), Y(1260), X(520), Y(1430)) { c -> c.hue in 35f..55f && c.sat > 0.6f && c.v > 0.8f }
            if (xRed > 0.3f && pauseR < 0.2f && !outOfLives(img) && (playOnG > 0.55f || (playOnG > 0.15f && playOnY > 0.3f))) {
                // "Out of Space!  Play On (800 coins)" — never tap the green button; tap2 = the red X
                // v1.63: tap = the yellow "Play On ▶" (watch an ad, no coins) — only when it really carries the red/white
                // video clapper icon in its lower half (a yellow button with a coin price would not)
                val isY = { c: Rgb -> c.hue in 35f..55f && c.sat > 0.6f && c.v > 0.8f }
                val clap = frac(img, X(250), Y(1320), X(390), Y(1410), isR)
                val ad = if (playOnY > 0.3f && clap > 0.12f) centroid(img, X(130), Y(1240), X(510), Y(1300), isY) else null
                log.append("out of space: playOnY=%.2f clapper=%.2f adButton=%s\n".format(playOnY, clap, ad))
                return Analysis(Screen.OUT_OF_SPACE, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    ad, log.toString(), tap2 = centroid(img, X(930), Y(400), X(1060), Y(560), isR))
            }
            if (pauseG > 0.5f && pauseR > 0.5f)
                return Analysis(Screen.PAUSE, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    centroid(img, X(220), Y(1160), X(860), Y(1290), isG), log.toString(), tap2 = centroid(img, X(220), Y(1370), X(860), Y(1500), isR))
            if (quitR > 0.6f && pauseG < 0.2f)
                return Analysis(Screen.QUIT_CONFIRM, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    null, log.toString(), tap2 = centroid(img, X(260), Y(1260), X(820), Y(1430), isR))
            if (startG > 0.45f)
                return Analysis(Screen.LEVEL_START, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    centroid(img, X(300), Y(1550), X(780), Y(1740), isG), log.toString())
            // v1.74: a "Hard" level's start popup may use a red Play button: same spot, only when nothing else red
            // (pause Quit, quit confirm, out of lives) is on screen
            val startR = frac(img, X(300), Y(1550), X(780), Y(1740), isR)
            if (startR > 0.45f && pauseR < 0.2f && quitR < 0.3f && pauseG < 0.2f && !outOfLives(img)) {
                log.append("level start (red Play) startR=%.2f\n".format(startR))
                return Analysis(Screen.LEVEL_START, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    centroid(img, X(300), Y(1550), X(780), Y(1740), isR), log.toString())
            }
            // v1.78: "Super Hard" start popup: purple Play (assumed same spot as green/red; not seen yet)
            val startP = frac(img, X(300), Y(1550), X(780), Y(1740), isPurple)
            if (startP > 0.45f && pauseR < 0.2f && quitR < 0.3f && pauseG < 0.2f && !outOfLives(img)) {
                log.append("level start (purple Play) startP=%.2f\n".format(startP))
                return Analysis(Screen.LEVEL_START, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(),
                    centroid(img, X(300), Y(1550), X(780), Y(1740), isPurple), log.toString())
            }
        }

        // ---- brightness of background probes
        // floor probes: several, because a returning jelly bouncing into the holder or one riding the belt can
        // cover any single one; the median decides
        val probes = listOf(patch(img, X(420), Y(1490), 8), patch(img, X(220), Y(1510), 8), patch(img, X(860), Y(1240), 6),
            patch(img, X(640), Y(1480), 8), patch(img, X(1030), Y(1500), 6), patch(img, X(60), Y(1560), 6), patch(img, X(540), Y(1240), 6))
        val vMed = probes.map { it.v }.sorted()[probes.size / 2]
        val sMed = probes.map { it.sat }.sorted()[probes.size / 2]
        if (vMed < 0.33f) {
            log.append("probes=$probes\n")
            if (findGloveTap(img, StringBuilder()) == null) findCloseX(img, log)?.let {
                return Analysis(Screen.POPUP, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, log.toString(), tap2 = it).also { p -> markOutOfLives(img, p, log) }
            }
            val t = findGloveTap(img, log)
            return Analysis(Screen.DIM, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), t ?: (X(540) to Y(330)), log.toString())
        }
        // v2.05 (log 083857, L59): a full revive row (7 jellies) + jellies on the belt covered the floor probes -> a game frame
        // was called a popup and a RED JELLY was tapped as its close X (3 times). The belt counter "n/5" is only readable on
        // the game screen (popups cover or dim it): if it reads, this is the game.
        val ctrGame = (sMed > 0.25f || vMed > 0.8f) && counterOk(Digits.readCounter(img, counterBox()))
        if (ctrGame) log.append("probes=$probes look like a popup, but the belt counter reads -> game screen\n")
        if ((sMed > 0.25f || vMed > 0.8f) && !ctrGame) {
            log.append("probes=$probes\n")
            findCloseX(img, log)?.let { return Analysis(Screen.POPUP, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, log.toString(), tap2 = it).also { p -> markOutOfLives(img, p, log) } }
            return Analysis(Screen.UNKNOWN, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, log.toString())
        }

        // ---- holder
        val holder = arrayOfNulls<Jelly>(5)
        for (i in 0 until 5) {
            val c = patch(img, X(HOLDER_X[i]), Y(HOLDER_SAMPLE_Y), X(14))
            val empty = slotEmpty(img, i, c)
            if (!empty) holder[i] = Jelly(true, i, X(HOLDER_X[i]), Y(HOLDER_Y), c)
        }

        // ---- deck front row + second row
        val deck = scanDeckRow(img, Y(DECK_SAMPLE_Y), Y(DECK_Y), 0)
        // a second-row jelly always sits behind a front-row one (same column); anything else is scenery
        val deck2 = scanDeckRow(img, Y(DECK2_SAMPLE_Y), Y(DECK2_Y), 1).filter { d -> deck.any { abs(it.x - d.x) < X(60) } }
            .mapIndexed { i, d -> if (d.index == i) d else Jelly(false, i, d.x, d.y, d.color).also { it.row = 1 } }

        // ---- v1.75 revive row (only after an ad revive this attempt: BotService sets scanRevive). A slot counts when
        // it was occupied by a similar colour on the previous read too (a jelly bouncing from the belt into the
        // holder passes through this strip).
        val revive = ArrayList<Jelly>()
        if (scanRevive) {
            val ry = Y(REVIVE_Y)
            val bg = patch(img, X(60), Y(1500), 6)
            val now = arrayOfNulls<Rgb>(6)
            for (k in 0 until 6) {
                val x = X(REVIVE_X0 + REVIVE_DX * k)
                val hits = listOf(patch(img, x, Y(1470), X(6)), patch(img, x - X(25), Y(1500), X(6)), patch(img, x + X(25), Y(1500), X(6))).count { it.dist(bg) > 70 }
                if (hits < 2) continue
                now[k] = patch(img, x, Y(1505), X(10), 1, true)
            }
            for (k in 0 until 6) {
                val c = now[k]; val prev = reviveSeen[k]
                reviveRun[k] = if (c != null && prev != null && prev.dist(c) <= 60) reviveRun[k] + 1 else if (c != null) 1 else 0
            }
            for (k in 0 until 6) {
                val c = now[k] ?: continue
                // v1.92: the row is scanned all the time now (user: a bot started mid-level must see it): a slot must stay
                // the same for 3 reads (a jelly bouncing from the belt into the holder passes through this strip)
                if (reviveRun[k] < 3) continue
                revive += Jelly(false, k, X(REVIVE_X0 + REVIVE_DX * k), ry, c).also { it.revive = true; it.row = -1 }
            }
            for (k in 0 until 6) reviveSeen[k] = now[k]
            for (j in revive) {
                j.ammo = Digits.readJelly(img, j.x, j.y, false, log, REVIVE_K)
                if (isRainbow(img, j.x, j.y)) { j.rainbow = true; j.firework = true }
            }
            // a real revive jelly shows its number; no number for 8 reads -> not a jelly
            revive.removeAll { it.ammo == null && !it.rainbow && reviveRun[it.index] < 8 }
        } else { reviveSeen.fill(null); reviveRun.fill(0) }

        // ---- links (連體嬰)
        findLinks(img, holder.filterNotNull(), deck, deck2, log)
        findReviveLinks(img, holder.filterNotNull(), revive, log)
        (holder.filterNotNull() + deck + revive).forEach { it.numSig = numberSig(img, it) }
        // ammo numbers (template matcher; ML Kit is unreliable on single digits)
        for (j in holder.filterNotNull() + deck) j.ammo = Digits.readJelly(img, j.x, j.y, false, log)
        // v1.83 (observe logs 174114 / 180738): the empty slot colour (#f8b563) with no readable number was taken for a
        // holder jelly ~100 times (dark pixels of a jelly flying over the slot broke slotEmpty). Cream jellies
        // (#f7c384, ~36 away) always show a number. Slot colour + no number = an empty slot.
        for (i in 0 until 5) {
            val h = holder[i] ?: continue
            if (h.color.dist(SLOT_RGB) < 12 || (h.ammo == null && h.color.dist(SLOT_RGB) < 20)) {
                h.links.forEach { it.links.remove(h) }; h.links.clear(); holder[i] = null
                log.append("H$i: slot colour and no number -> empty slot (something passing over it)\n")
            }
        }
        for (j in deck2) j.ammo = Digits.readJelly(img, j.x, j.y, true, log)
        // ice blocks: light-blue cube with a dark-teal counter
        for (j in deck + deck2) if (j.ammo == null && isIce(img, j.x, j.y)) {
            val n = Digits.readIce(img, j.x, j.y, log) ?: continue     // no teal counter -> just a light-blue jelly
            j.ice = n
            j.ammo = 0
            j.links.forEach { it.links.remove(j) }; j.links.clear()
            log.append("ice block at ${j.key} count=${j.ice}\n")
        }
        // v1.72 rainbow drops (before fireworks): red + yellow-green + green-cyan + blue on one body
        for (j in holder.filterNotNull() + deck + deck2) if (j.ice == null && isRainbow(img, j.x, j.y)) {
            j.rainbow = true; j.firework = true; j.cluster = -1
            j.links.forEach { it.links.remove(j) }; j.links.clear()
            log.append("rainbow drop at ${j.key}\n")
        }
        // fireworks: red cone over a narrow non-red body, floor visible on both sides
        for (j in deck + deck2) if (j.ice == null && !j.rainbow && isFirework(img, j.x, j.y)) {
            j.firework = true; j.ammo = 0
            j.links.forEach { it.links.remove(j) }; j.links.clear()
            log.append("firework at ${j.key}\n")
        }
        // v1.89 scissors: light blue-grey blades (screenshot L45: 18 % of the patch, every jelly 0 %); colour = handles
        for (j in deck + deck2) if (j.ice == null && !j.firework && !j.rainbow && isScissors(img, j.x, j.y)) {
            j.scissors = true; j.ammo = 0
            j.scColor = scissorsColour(img, j.x, j.y)
            j.links.forEach { it.links.remove(j) }; j.links.clear()
            log.append("scissors at ${j.key} (${j.scColor})\n")
        }
        // cloth-covered jellies: a big solid dark "?" on a light grey cloth (no readable number)
        for (j in deck + deck2) if (j.ice == null && !j.firework && !j.scissors && isCloth(img, j.x, j.y)) {
            j.cloth = true; j.ammo = null
            j.links.forEach { it.links.remove(j) }; j.links.clear()
            log.append("cloth jelly at ${j.key} (unknown colour and number)\n")
        }
        // v1.72: remembered hidden ropes of front jellies
        run {
            val seen = HashSet<Int>()
            for (j in deck) {
                val col = j.x / X(40).coerceAtLeast(1)
                val st = stickyRope[col] ?: stickyRope[col - 1] ?: stickyRope[col + 1]
                if (j.hiddenLink && j.links.isEmpty()) { stickyRope.keys.removeAll { abs(it - col) <= 1 }; stickyRope[col] = j.color to j.ammo; seen += col; continue }
                if (st == null) continue
                val same = j.color.dist(st.first) < 45 && (j.ammo == null || st.second == null || j.ammo == st.second) && !j.firework && !j.cloth && j.ice == null
                if (same && j.links.isEmpty()) {
                    j.hiddenLink = true; seen += col
                    log.append("rope (sticky) ${j.key} -> deeper partner: seen before, now hidden (cloth?) - still blocked\n")
                }
            }
            // a front jelly that left (or now shows its rope to a visible partner) frees its column
            stickyRope.keys.removeAll { k -> k !in seen && (seen.none { abs(it - k) <= 1 }) }
        }
        counter = acceptCounter(Digits.readCounter(img, counterBox(), log), log)

        // ---- conveyor
        val beltJ0 = scanBelt(img)
        for (bj in beltJ0) bj.ammo = Digits.readJelly(img, bj.x, bj.y, false, null)
        // round a belt corner one jelly makes a longer run and got split in two: a same-coloured piece without a
        // number next to a numbered one right beside it is the same jelly
        val beltJ = beltJ0.filterNot { a -> a.ammo == null && beltJ0.any { o -> o !== a && abs(o.pos - a.pos) < 110f && o.ammo != null && o.color.dist(a.color) < 60 } }
        val conveyor = beltJ.map { it.color }

        // ---- board
        // jellies riding the belt can poke into the board box: never read them as cubes
        val board = readBoard(img, log, beltJ.map { it.x to it.y })?.let { detectNets(img, it, log) }

        if (board != null) {
            holder.forEach { it?.cluster = matchCluster(it!!.color, board.clusters) }
            deck.forEach { it.cluster = matchCluster(it.color, board.clusters) }
            deck2.forEach { it.cluster = matchCluster(it.color, board.clusters, 190f) }
            (deck + deck2).forEach { if (it.ice != null || it.cloth || it.firework || it.scissors) it.cluster = -1 }
            holder.forEach { if (it?.rainbow == true) it.cluster = -1 }
            revive.forEach { it.cluster = if (it.firework) -1 else matchCluster(it.color, board.clusters) }
        }
        val convCl = if (board != null) conveyor.map { matchCluster(it, board.clusters) } else conveyor.map { -1 }
        if (board != null) beltJ.forEach { it.cluster = matchCluster(it.color, board.clusters) }
        log.append("holder=${holder.toList()}\n")
        log.append("deck=$deck\n")
        log.append("deck2=$deck2\n")
        log.append("belt=$beltJ\n")
        if (board != null) {
            log.append("board ${board.cols}x${board.rows} pitch=%.2f o=(%.1f,%.1f) total=${board.total}\n".format(board.pitch, board.ox, board.oy))
            board.clusters.forEachIndexed { i, c -> log.append("  ${'A' + i}: $c n=${board.counts[i]}\n") }
            log.append(board.ascii())
        } else log.append("board=null\n")
        // v2.07 (replay of log 090407, f609–f616): an AppLovin ad photo was read as the level with 32–36 "jellies on the
        // belt" and no counter. The belt holds at most 6: without a readable counter that many belt jellies = not the game.
        if (counter == null && beltJ.size > 6) {
            log.append("not the game: ${beltJ.size} belt jellies and no belt counter\n")
            return Analysis(Screen.UNKNOWN, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, log.toString())
        }
        val tier = bannerTier(img)
        return Analysis(Screen.GAME, board, holder, deck, deck2, conveyor, null, log.toString(), convCl).also { an ->
            an.levelTier = tier
            counter?.let { (free, cap) -> an.beltCount = cap - free; an.beltFromCounter = true; an.beltCap = cap }
            an.belt = beltJ; an.scale = s; an.yOff = yOffset; an.revive = revive
        }
    }

    private fun scanDeckRow(img: Img, sampleY: Int, tapY: Int, row: Int): List<Jelly> {
        val out = ArrayList<Jelly>()
        // background = the floor at the far left/right of the row (a full row of wide ice blocks can cover
        // more than half of it, so the row median is not safe)
        val xs = (X(110) until X(970) step 2).toList()
        val rowPx = xs.map { img.c(it, sampleY) }
        val edge = ((X(30) until X(75) step 3) + (X(1005) until X(1050) step 3)).map { img.c(it, sampleY) }
        val bg = Rgb(edge.map { (it shr 16) and 255 }.sorted()[edge.size / 2], edge.map { (it shr 8) and 255 }.sorted()[edge.size / 2], edge.map { it and 255 }.sorted()[edge.size / 2])
        var segStart = -1; var gap = 0
        val segs = ArrayList<IntArray>()
        for ((i, x) in xs.withIndex()) {
            val c = Rgb.of(rowPx[i])
            // (background now comes from the floor at the row ends, so dim grey-blue second-row jellies count too)
            val on = bg.dist(c) > (if (row == 0) 70 else 50) && (row == 0 || c.v > 0.3f)
            if (on) { if (segStart < 0) segStart = x; gap = 0 }
            else if (segStart >= 0) { gap += 2; if (gap > X(14)) { segs += intArrayOf(segStart, x - gap); segStart = -1; gap = 0 } }
        }
        if (segStart >= 0) segs += intArrayOf(segStart, xs.last())
        for (sg in segs) {
            if (sg[1] - sg[0] < X(70)) continue
            // a wide segment may be two jellies joined by a rope: split at jelly pitch
            val width = sg[1] - sg[0]
            val n = max(1, ((width + X(40)) / X(187).toFloat()).roundToInt())
            for (k in 0 until n) {
                val cx = sg[0] + (width * (2 * k + 1)) / (2 * n)
                val col = patch(img, cx, sampleY + X(6), X(14))
                out += Jelly(false, out.size, cx, tapY, col).also { it.row = row }
            }
        }
        return out
    }

    /**
     * A rope is a saturated line crossing the gap between two jellies. Samples are taken
     * along the candidate's own direction around the midpoint, so two crossing diagonals
     * are told apart.
     */
    private fun ropeBetween(img: Img, a: Jelly, b: Jelly): Boolean {
        val dx = (b.x - a.x).toFloat(); val dy = (b.y - a.y).toFloat()
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val ux = dx / len; val uy = dy / len
        val mx = (a.x + b.x) / 2f; val my = (a.y + b.y) / 2f
        val sameRow = abs(dy) < X(20)
        val sameCol = abs(dx) < X(40)
        // same column (jelly directly behind): only the short gap between the two bodies is checked
        val offs = when { sameRow -> intArrayOf(-12, -6, 0, 6, 12); sameCol -> intArrayOf(-8, -4, 0, 4, 8); else -> intArrayOf(-30, -20, -10, 0, 10, 20, 30) }
        // (a rope to the jelly behind often leaves from the side of the body, not the middle)
        val perp = when { sameRow -> X(24); sameCol -> X(22); else -> X(4) }
        val bg = patch(img, X(60), my.roundToInt(), 6)
        var hit = 0
        val ks = ArrayList<Int>()
        for (o in offs) {
            val x = (mx + ux * X(o)).roundToInt(); val y = (my + uy * X(o)).roundToInt()
            var found = false
            var k = -perp
            while (k <= perp) {
                // perpendicular direction (-uy, ux)
                val p = Rgb.of(img.c((x - uy * k).roundToInt(), (y + ux * k).roundToInt()))
                if (isRopePixel(p, bg, sameCol)) { found = true; ks += k; break }
                k += 2
            }
            if (found) hit++
        }
        // a rope that joins these two runs along the line between them; another rope merely crossing the gap
        // (e.g. a long rope from the front row to a deeper jelly) cuts it at a steep angle -> the hits drift sideways
        if ((sameRow || sameCol) && ks.size >= 2 && ks.max() - ks.min() > X(14)) return false
        return hit >= offs.size - 1
    }

    /** is there rope just below [j] (between it and the row behind), near its column? */
    private fun ropeContinues(img: Img, j: Jelly): Boolean {
        val bg = patch(img, X(60), j.y + X(95), 6)
        var hit = 0
        for (dy in intArrayOf(86, 94, 102)) {
            val y = j.y + X(dy); if (y >= img.h) continue
            var k = -X(30)
            while (k <= X(30)) { if (isRopePixel(Rgb.of(img.c(j.x + k, y)), bg, true)) { hit++; break }; k += 2 }
        }
        return hit >= 2
    }

    /** rope pixels are either coloured (red/purple/… rope) or dark (black rope); background is grey, slots are beige */
    private fun isRopePixel(p: Rgb, bg: Rgb, allowLight: Boolean): Boolean {
        val beige = p.hue in 20f..42f && p.sat in 0.40f..0.72f && p.v > 0.8f
        if (beige) return false
        // coloured rope, dark (black) rope, or light grey/white rope clearly brighter than the grey background
        return (p.sat > 0.38f && p.v > 0.35f) || p.v < 0.33f || (allowLight && p.sat < 0.2f && p.v > 0.75f && p.dist(bg) > 60)
    }

    /** Bit pattern of the white digits on a jelly: changes whenever the number changes. */
    private fun numberSig(img: Img, j: Jelly): String {
        val sb = StringBuilder()
        for (gy in 0 until 6) for (gx in 0 until 12) {
            val x = j.x + X(-55 + gx * 10); val y = j.y + X(-27 + gy * 11)
            val c = img.c(x, y)
            sb.append(if (((c shr 16) and 255) > 225 && ((c shr 8) and 255) > 225 && (c and 255) > 225) '1' else '0')
        }
        return sb.toString()
    }

    /** v1.75: BotService turns this on after an ad revive in the current attempt */
    @Volatile var scanRevive = false
    private val reviveRun = IntArray(6)
    private val reviveSeen = arrayOfNulls<Rgb>(6)

    /**
     * v1.75: ropes in the revive row (neighbours) and between the revive row and the holder (user 11/30: a twin can
     * be split, one in the holder, one in the revive row). A holder–revive rope crosses the empty strip between the
     * two rows (y ≈ 1540–1585) along the straight line between the two jellies; another rope only crosses that line
     * at one point. Visual ropes are a hint only: a tap that does nothing teaches the bot anyway (Planner bans).
     */
    private fun findReviveLinks(img: Img, holder: List<Jelly>, revive: List<Jelly>, log: StringBuilder) {
        if (revive.isEmpty()) return
        for (i in 0 until revive.size - 1) {
            val a = revive[i]; val b = revive[i + 1]
            if (b.index == a.index + 1 && ropeBetween(img, a, b)) { a.links += b; b.links += a; log.append("link ${a.key}-${b.key}\n") }
        }
        // only points of the line that lie on bare floor (outside every jelly body) count, and the rope there must
        // have the colour of one of its two ends (ropes are coloured like the jellies they tie)
        val bodies = holder.map { Triple(it.x, it.y, X(72)) } + revive.map { Triple(it.x, it.y, X(58)) }
        val bg = patch(img, X(60), Y(1562), 6)
        for (r in revive) for (h in holder) {
            var n = 0; var hit = 0
            val len = hypot((h.x - r.x).toDouble(), (h.y - r.y).toDouble()).toFloat()
            val px = -(h.y - r.y) / len; val py = (h.x - r.x) / len
            for (t in 1..59) {
                val f = t / 60f
                val x = r.x + (h.x - r.x) * f; val y = r.y + (h.y - r.y) * f
                if (bodies.any { (bx, by, rad) -> (x - bx) * (x - bx) + (y - by) * (y - by) < rad * rad }) continue
                n++
                var k = -X(6)
                while (k <= X(6)) {
                    val p = Rgb.of(img.c((x + px * k).roundToInt(), (y + py * k).roundToInt()))
                    if (isRopePixel(p, bg, false) && p.sat > 0.38f && (p.dist(r.color) < 110 || p.dist(h.color) < 110)) { hit++; break }
                    k += 2
                }
            }
            if (n >= 3 && hit >= n * 0.85f) { r.links += h; h.links += r; log.append("link ${h.key}-${r.key} (holder ↔ revive row, $hit/$n floor points)\n") }
        }
        log.append("revive row=$revive\n")
    }

    private fun findLinks(img: Img, holder: List<Jelly>, deck: List<Jelly>, deck2: List<Jelly>, log: StringBuilder) {
        val pairs = ArrayList<Pair<Jelly, Jelly>>()
        val adj = X(280)
        val hs = holder.sortedBy { it.index }
        for (i in 0 until hs.size - 1) if (hs[i + 1].index == hs[i].index + 1) pairs += hs[i] to hs[i + 1]
        for (i in deck.indices) for (j in i + 1 until deck.size) if (abs(deck[i].x - deck[j].x) < adj) pairs += deck[i] to deck[j]
        for (a in deck) for (b in deck2) if (abs(a.x - b.x) in X(120)..adj || abs(a.x - b.x) < X(40)) pairs += a to b
        for (i in deck2.indices) for (j in i + 1 until deck2.size) if (abs(deck2[i].x - deck2[j].x) < adj) pairs += deck2[i] to deck2[j]
        for ((a, b) in pairs) {
            if (!ropeBetween(img, a, b)) continue
            // front jelly with a rope down to the jelly behind it: if the rope carries on below that jelly, it
            // belongs to a deeper (unseen) partner and only passes behind the second-row jelly
            // v1.91 (log 172407, L49): that was a same-column TRIPLET (yellow 40 - yellow 40 - one more below): the rope goes
            // straight down through the column. A chain in one column leaves together from the front (user: 同一欄串在一起也
            // 可以), so link front + second row and note that the chain goes on below (one more seat, partner unknown).
            // If the rope really only passed behind, the tap does nothing and the "try once -> TETHERED" rule takes over.
            if (!a.inHolder && a.row == 0 && b.row == 1 && abs(a.x - b.x) < X(40) && ropeContinues(img, b)) {
                a.links += b; b.links += a; b.deeperChain = true
                log.append("chain ${a.key}-${b.key} continues below ${b.key} (same column: leaves together, partner below unknown)\n"); continue
            }
            a.links += b; b.links += a; log.append("link ${a.key}-${b.key}\n")
        }
    }

    /** RGB distance: jelly bodies and cube faces use nearly the same colours. */
    /**
     * v1.59: match by the game's colour families first (see Palette): the jelly is classified against jelly
     * references, every cluster against cube references, and only clusters of the same family are candidates
     * (direct matching among them, e.g. gray vs slate). When the jelly's family is known and every cluster is
     * classified but none has that family, the colour is simply not on the board (-1).
     * Anything not clearly classified falls back to the v1.58 direct matching (RGB L1 + 4 per degree of hue),
     * restricted to the clusters whose family is unknown when the jelly's family is known.
     */
    fun matchCluster(j: Rgb, clusters: List<Rgb>, limit: Float = 150f): Int {
        val jf = Palette.jelly(j)
        if (jf != null) {
            val cf = clusters.map { Palette.cube(it) }
            val same = clusters.indices.filter { cf[it] == jf }
            if (same.size == 1) return same[0]
            if (same.size > 1) {
                // two clusters of one family (gray #60637f vs slate #565874): brightness matters here, so the
                // plain direct matching decides between them (no distance limit: the family is already certain)
                // v1.84 (log 185324, L42): RGB L1 sent the slate jellies (#646891) to a NEUTRAL gray cluster (#575d65,
                // 45 cubes) instead of the slate one (#515570, 201 cubes): L1 68 vs 71. The difference is the blue
                // tint, which L1 barely sees -> COLOUR CHECK "gray 220/58" all level. Full CIE ΔE (kL = 1) keeps the
                // brightness term of the old #60637f/#565874 case and weighs the tint: slate 11.5 vs neutral 20.7.
                val pj = Palette.lab(j)
                return same.minByOrNull { Palette.dist(pj, Palette.lab(clusters[it]), 1.0) } ?: same[0]
            }
            val unknown = clusters.indices.filter { cf[it] == null }
            if (unknown.isEmpty()) return -1
            return unknown.getOrNull(directMatch(j, unknown.map { clusters[it] }, limit)) ?: -1
        }
        return directMatch(j, clusters, limit)
    }

    /** v1.58 matching: RGB L1 within [limit], ranked by L1 + 4 per degree of hue for two clearly coloured pixels */
    fun directMatch(j: Rgb, clusters: List<Rgb>, limit: Float = 150f): Int {
        var best = -1; var bs = Float.MAX_VALUE
        val jc = j.sat > 0.35f && j.v > 0.3f
        clusters.forEachIndexed { i, c ->
            val d = j.dist(c).toFloat()
            if (d < limit) {
                val sc = d + (if (jc && c.sat > 0.35f && c.v > 0.3f) 4f * Rgb.hueDiff(j.hue, c.hue) else 0f)
                if (sc < bs) { bs = sc; best = i }
            }
        }
        return best
    }

    private inline fun frac(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, pred: (Rgb) -> Boolean): Float {
        var n = 0; var k = 0
        var y = y0
        while (y < y1) { var x = x0; while (x < x1) { n++; if (pred(Rgb.of(img.c(x, y)))) k++; x += 8 }; y += 8 }
        return if (n == 0) 0f else k.toFloat() / n
    }

    private inline fun centroid(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, pred: (Rgb) -> Boolean): Pair<Int, Int>? {
        var sx = 0L; var sy = 0L; var k = 0
        var y = y0
        while (y < y1) { var x = x0; while (x < x1) { if (pred(Rgb.of(img.c(x, y)))) { sx += x; sy += y; k++ }; x += 4 }; y += 4 }
        return if (k == 0) null else (sx / k).toInt() to (sy / k).toInt()
    }

    /** Jellies on the belt, scanning the path from the launcher in travel order. */
    private fun scanBelt(img: Img): List<BeltJelly> {
        val track = Rgb(83, 68, 61)
        val out = ArrayList<BeltJelly>()
        var run = ArrayList<Pair<FloatArray, Rgb>>()
        var runId = 0
        fun flush() {
            if (run.size >= 10) {
                // touching jellies (a linked group) form one long run: split it by jelly length
                val len = run.last().first[2] - run.first().first[2]
                val n = maxOf(1, (len / 100f).roundToInt())
                for (k in 0 until n) {
                    val part = run.subList(run.size * k / n, run.size * (k + 1) / n)
                    if (part.isEmpty()) continue
                    val cs = part.map { it.second }
                    val col = Rgb(cs.map { it.r }.sorted()[cs.size / 2], cs.map { it.g }.sorted()[cs.size / 2], cs.map { it.b }.sorted()[cs.size / 2])
                    val mid = part[part.size / 2].first
                    out += BeltJelly(mid[2], X(mid[0].roundToInt()), Y(mid[1].roundToInt()), col, null, run = runId)
                }
                runId++
            }
            run = ArrayList()
        }
        for (p in Belt.path) {
            if (p[2] < 40f) continue                       // launcher graphics
            val c = patch(img, X(p[0].roundToInt()), Y(p[1].roundToInt()), 3, 3)
            val chevron = c.hue in 10f..45f && c.sat < 0.45f && c.v in 0.25f..0.55f
            val isTrack = c.dist(track) < 50 || chevron
            if (!isTrack) run.add(p to c) else flush()
        }
        flush()
        return out
    }

    // ------------------------------------------------------------ nets (v1.89, L45)
    /**
     * A net (網格) is a coloured mesh over a block of cubes, framed by a thick border of the same colour. Netted cubes
     * can't be hit until a deck pair of scissors (剪刀) of the net's colour reaches the front and cuts it (the scissors
     * go out by themselves). Per cell: the mesh lines are saturated pixels whose hue is far from the cube's own hue.
     * Netted cells become [NET] in the returned board (the cube colour is kept in netOrig).
     */
    fun detectNets(img: Img, b0: Board, log: StringBuilder): Board {
        var b = b0
        val n = b.cells.size
        class Cell(val g1: Rgb, val n1: Int, val g2: Rgb?, val n2: Int, val dark: Rgb, val nDark: Int, val tot: Int)
        val half = (b.pitch * 0.42f).toInt().coerceAtLeast(3)
        fun binOf(q: Rgb) = ((q.hue / 30f).toInt()) % 12
        fun bd(a: Int, c: Int) = minOf((a - c + 12) % 12, (c - a + 12) % 12)
        val info = arrayOfNulls<Cell>(n)
        for (i in 0 until n) {
            if (b.cells[i] < 0) continue
            val r = i / b.cols; val c = i % b.cols
            val cx = (b.ox + (c + 0.5f) * b.pitch).toInt(); val cy = (b.oy + (r + 0.5f) * b.pitch).toInt()
            val hb = IntArray(12); val sums = Array(12) { LongArray(3) }
            var tot = 0; val dk = LongArray(3); var nd = 0
            var y = cy - half
            while (y <= cy + half) {
                var x = cx - half
                while (x <= cx + half) {
                    if (!inMask(x, y)) {
                        val q = Rgb.of(img.c(x, y)); tot++
                        if (q.sat > 0.45f && q.v > 0.30f) { val k = binOf(q); hb[k]++; sums[k][0] += q.r.toLong(); sums[k][1] += q.g.toLong(); sums[k][2] += q.b.toLong() }
                        else { nd++; dk[0] += q.r.toLong(); dk[1] += q.g.toLong(); dk[2] += q.b.toLong() }
                    }
                    x += 2
                }
                y += 2
            }
            if (tot < 10) continue
            fun grp(m: Int): Pair<Rgb, Int> {
                var cnt = 0; val sm = LongArray(3)
                for (k in intArrayOf((m + 11) % 12, m, (m + 1) % 12)) { cnt += hb[k]; for (t in 0..2) sm[t] += sums[k][t] }
                return if (cnt == 0) Rgb(0, 0, 0) to 0 else Rgb((sm[0] / cnt).toInt(), (sm[1] / cnt).toInt(), (sm[2] / cnt).toInt()) to cnt
            }
            val m1 = hb.indices.maxBy { hb[it] }
            if (hb[m1] == 0) continue
            val m2 = hb.indices.filter { bd(it, m1) >= 2 }.maxByOrNull { hb[it] + hb[(it + 1) % 12] + hb[(it + 11) % 12] }
            val (c1, n1) = grp(m1)
            val (c2, n2) = if (m2 != null) grp(m2) else (null to 0)
            val darkC = if (nd > 0) Rgb((dk[0] / nd).toInt(), (dk[1] / nd).toInt(), (dk[2] / nd).toInt()) else Rgb(0, 0, 0)
            info[i] = Cell(c1, n1, if (n2 > 0) c2 else null, n2, darkC, nd, tot)
        }
        // candidates: two clearly different colours in one cell (mesh over a cube), or a few coloured lines on a dark cube
        fun cand(i: Int): Boolean {
            val ci = info[i] ?: return false
            if (ci.g2 != null && ci.n2 >= ci.tot * 0.05f && ci.n1 >= ci.tot * 0.05f) return true
            return ci.n1 in (ci.tot * 0.06f).toInt()..(ci.tot * 0.5f).toInt() && ci.nDark > ci.tot / 2 && ci.dark.v < 0.35f
        }
        val comp = IntArray(n) { -1 }; var nComp = 0
        val comps = ArrayList<List<Int>>()
        for (s0 in 0 until n) {
            if (comp[s0] >= 0 || !cand(s0)) continue
            val q = ArrayDeque<Int>(); q += s0; comp[s0] = nComp; val mem = ArrayList<Int>()
            while (q.isNotEmpty()) {
                val i = q.removeFirst(); mem += i
                val r = i / b.cols; val c = i % b.cols
                for ((rr, cc) in listOf(r - 1 to c, r + 1 to c, r to c - 1, r to c + 1)) {
                    if (rr !in 0 until b.rows || cc !in 0 until b.cols) continue
                    val j = rr * b.cols + cc
                    if (comp[j] < 0 && cand(j)) { comp[j] = nComp; q += j }
                }
            }
            comps += mem; nComp++
        }
        // clusters with ≥ 5 cubes outside every candidate area: the board's clean colours
        val cleanCols = (0 until n).filter { b.cells[it] >= 0 && comp[it] < 0 }.groupingBy { b.cells[it] }.eachCount()
            .filter { it.value >= 5 }.keys.mapNotNull { b.clusters.getOrNull(it) }
        val nets = ArrayList<Rgb>(); val netOf = IntArray(n) { -1 }
        val cubeCol = HashMap<Int, Rgb>()
        for (mem in comps) {
            if (mem.size < 6) continue
            // the frame: a thick border of the net colour drawn along the block's outline -> sample the bounding box edges
            val r0 = mem.minOf { it / b.cols }; val r1 = mem.maxOf { it / b.cols }
            val c0 = mem.minOf { it % b.cols }; val c1 = mem.maxOf { it % b.cols }
            val hb = IntArray(12); val sums = Array(12) { LongArray(3) }
            val xa = b.ox + c0 * b.pitch; val xb = b.ox + (c1 + 1) * b.pitch
            val ya = b.oy + r0 * b.pitch; val yb = b.oy + (r1 + 1) * b.pitch
            fun probe(x: Float, y: Float) {
                if (inMask(x.toInt(), y.toInt())) return
                val q = Rgb.of(img.c(x.toInt(), y.toInt()))
                if (q.sat > 0.45f && q.v > 0.30f) { val k = binOf(q); hb[k]++; sums[k][0] += q.r.toLong(); sums[k][1] += q.g.toLong(); sums[k][2] += q.b.toLong() }
            }
            val steps = 60
            for (t in 0..steps) for (d in 1..4) {
                val f = t.toFloat() / steps; val o = b.pitch * 0.07f * d
                probe(xa + (xb - xa) * f, ya + o); probe(xa + (xb - xa) * f, yb - o)
                probe(xa + o, ya + (yb - ya) * f); probe(xb - o, ya + (yb - ya) * f)
            }
            // v1.89b (log 164403, L46): the candidate area spilled into the cyan cubes around a red net, the bounding box
            // edges were cyan and the "net" became cyan over the whole board. The mesh colour is the one found in (almost)
            // every netted cell, whatever the cubes under it are; the frame only breaks ties (one uniform block under the net).
            val inCells = IntArray(12)
            for (i in mem) {
                val ci = info[i]!!
                val bins = HashSet<Int>()
                for (g in listOfNotNull(ci.g1, ci.g2)) { val k = binOf(g); bins += k; bins += (k + 1) % 12; bins += (k + 11) % 12 }
                for (k in bins) inCells[k]++
            }
            val top = inCells.maxOrNull() ?: 0
            val peaks = (0 until 12).filter { k -> inCells[k] >= top * 0.5f && inCells[k] >= inCells[(k + 1) % 12] && inCells[k] >= inCells[(k + 11) % 12] }
                .sortedByDescending { inCells[it] }
                .fold(ArrayList<Int>()) { acc, k -> if (acc.none { bd(it, k) <= 1 }) acc += k; acc }.take(3)
            // the cubes' own colour is what the board memory mostly holds for these cells; the mesh colour is not
            // (L45: red cubes in every cell, green mesh in 61 % -> green; L46: red mesh in every cell over cyan/orange/black)
            fun memFrac(k: Int) = mem.count { i -> mCube[key(lastKr0 + i / b.cols, lastKc0 + i % b.cols)]?.let { it.chromatic && bd(binOf(it), k) <= 1 } == true }.toFloat() / mem.size
            val m = peaks.filter { memFrac(it) < 0.5f }.maxByOrNull { inCells[it] } ?: continue
            if (netDebug) log.append("net? peaks ${peaks.joinToString { "${it * 30}°:${inCells[it]}/mem %.2f".format(memFrac(it)) }} -> ${m * 30}°\n")
            // net colour: the mesh pixels of the cells that carry it
            var cnt = 0; val sm = LongArray(3)
            for (i in mem) { val ci = info[i]!!; for (g in listOfNotNull(ci.g1, ci.g2)) if (bd(binOf(g), m) <= 1) { cnt++; sm[0] += g.r.toLong(); sm[1] += g.g.toLong(); sm[2] += g.b.toLong() } }
            if (cnt < 6) continue
            val frame = Rgb((sm[0] / cnt).toInt(), (sm[1] / cnt).toInt(), (sm[2] / cnt).toInt())
            if (netDebug) log.append("net? comp ${mem.size} cells rows $r0..$r1 cols $c0..$c1 frame $frame\n")
            var j = nets.indexOfFirst { Rgb.hueDiff(it.hue, frame.hue) < 25f && abs(it.v - frame.v) < 0.3f }
            if (j < 0) { nets += frame; j = nets.size - 1 }
            var marked = 0
            for (i in mem) {
                val ci = info[i]!!
                // which of the cell's colours is the mesh? the one matching the frame; the other is the cube
                val g1Mesh = Rgb.hueDiff(ci.g1.hue, frame.hue) < 35f
                val g2Mesh = ci.g2 != null && Rgb.hueDiff(ci.g2.hue, frame.hue) < 35f
                val cube = when {
                    g1Mesh && ci.g2 != null && !g2Mesh -> ci.g2
                    g2Mesh && !g1Mesh -> ci.g1
                    g1Mesh && ci.g2 == null -> ci.dark
                    else -> null
                } ?: continue
                netOf[i] = j; cubeCol[i] = cube; marked++
            }
            // v1.89b (log 164403, L45 after the yellow net was cut): the cyan cubes themselves were taken for a cyan net and
            // their remembered colours were overwritten. A net's colour is never the colour most of its cubes already have.
            val same = mem.filter { netOf[it] == j }.count { i -> mCube[key(lastKr0 + i / b.cols, lastKc0 + i % b.cols)]?.let { it.chromatic && Rgb.hueDiff(it.hue, frame.hue) < 30f } == true }
            if (marked >= 6 && same > marked / 2) { if (netDebug) log.append("net? rejected: $same of $marked cubes already have the net's colour\n"); marked = 0 }
            // v1.90b (log 170120, L47 moon picture, no net at all): two cyan shades + indigo + orange looked like "mesh over
            // cubes" in hundreds of cells. A real net always has its thick straight FRAME in the net colour around the
            // block: check the 4 edges of the marked area (a band just inside each edge), ≥ 3 edges must be ≥ 55 % net colour.
            if (marked >= 6) {
                val mk0 = mem.filter { netOf[it] == j }
                val er0 = mk0.minOf { it / b.cols }; val er1 = mk0.maxOf { it / b.cols }
                val ec0 = mk0.minOf { it % b.cols }; val ec1 = mk0.maxOf { it % b.cols }
                val ex0 = b.ox + ec0 * b.pitch; val ex1 = b.ox + (ec1 + 1) * b.pitch
                val ey0 = b.oy + er0 * b.pitch; val ey1 = b.oy + (er1 + 1) * b.pitch
                fun edge(horizontal: Boolean, at: Float, inward: Float): Float {
                    var hit = 0; var tot = 0
                    for (t in 0..40) {
                        val f = 0.05f + 0.9f * t / 40f
                        var best = false
                        for (d in 0..5) {
                            val o = at + inward * b.pitch * 0.06f * d
                            val x = if (horizontal) ex0 + (ex1 - ex0) * f else o
                            val y = if (horizontal) o else ey0 + (ey1 - ey0) * f
                            if (inMask(x.toInt(), y.toInt())) continue
                            val q = Rgb.of(img.c(x.toInt(), y.toInt()))
                            if (q.sat > 0.4f && q.v > 0.3f && Rgb.hueDiff(q.hue, frame.hue) < 22f) { best = true; break }
                        }
                        tot++; if (best) hit++
                    }
                    return if (tot == 0) 0f else hit.toFloat() / tot
                }
                val edges = floatArrayOf(edge(true, ey0, 1f), edge(true, ey1, -1f), edge(false, ex0, 1f), edge(false, ex1, -1f))
                var good = edges.count { it >= 0.55f }
                // too small to be a framed block (L47: a 13-cell patch of darker blue inside the picture passed the edge test)
                if ((er1 - er0 + 1) < 5 || (ec1 - ec0 + 1) < 5) good = 0
                if (netDebug) log.append("net? frame edges ${edges.joinToString { "%.2f".format(it) }}\n")
                if (good < 3) { if (netDebug) log.append("net? rejected: no frame (${edges.joinToString { "%.2f".format(it) }})\n"); marked = 0 }
            }
            if (marked < 6) { for (i in mem) if (netOf[i] == j) { netOf[i] = -1; cubeCol.remove(i) }; continue }
            // the net covers its whole framed block: fill the bounding box of the marked cells (thin mesh can miss a cell)
            val mk = mem.filter { netOf[it] == j }
            val fr0 = mk.minOf { it / b.cols }; val fr1 = mk.maxOf { it / b.cols }
            val fc0 = mk.minOf { it % b.cols }; val fc1 = mk.maxOf { it % b.cols }
            for (r in fr0..fr1) for (c in fc0..fc1) {
                val i = r * b.cols + c
                if (b.cells[i] < 0 || netOf[i] >= 0) continue
                val ci = info[i] ?: continue
                netOf[i] = j
                cubeCol[i] = when {
                    Rgb.hueDiff(ci.g1.hue, frame.hue) >= 35f && ci.n1 > 0 -> ci.g1
                    ci.g2 != null && Rgb.hueDiff(ci.g2.hue, frame.hue) >= 35f -> ci.g2
                    else -> ci.dark
                }
            }
            // one colour per cube colour inside a net (shading made every cell a little different)
            val inNet = cubeCol.keys.filter { netOf[it] == j }
            for ((_, idx) in inNet.groupBy { val q = cubeCol[it]!!; if (q.sat < 0.3f || q.v < 0.3f) -1 else ((q.hue + 15f) / 30f).toInt() % 12 }) {
                val rs = idx.map { cubeCol[it]!!.r }.sorted(); val gs = idx.map { cubeCol[it]!!.g }.sorted(); val bs = idx.map { cubeCol[it]!!.b }.sorted()
                var med = Rgb(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
                // the same colour outside any net (L46: cyan under the net read darker than the cyan around it) -> use it
                cleanCols.filter { it.chromatic && med.chromatic && Rgb.hueDiff(it.hue, med.hue) < 15f && abs(it.v - med.v) < 0.3f && abs(it.sat - med.sat) < 0.2f }
                    .minByOrNull { Rgb.hueDiff(it.hue, med.hue) }?.let { med = it }
                for (i in idx) cubeCol[i] = med
            }
        }
        if (netOf.none { it >= 0 }) return b
        // the board memory saw mesh-polluted colours for these cubes: store the cube colour itself (clean clusters now,
        // and the right colour once the net is cut)
        var fixed = 0
        for ((i, col) in cubeCol) {
            val k = key(lastKr0 + i / b.cols, lastKc0 + i % b.cols)
            val old = mCube[k] ?: continue
            if (old.dist(col) > 12) { mCube[k] = col; fixed++ }
        }
        if (fixed > 0) b = memoryBoard(lastPx, lastPy, b.pitch)
        val cells = b.cells.copyOf(); val orig = IntArray(cells.size) { -1 }
        for (i in 0 until n) if (netOf[i] >= 0 && i < cells.size && cells[i] >= 0) { orig[i] = cells[i]; cells[i] = NET }
        val out = Board(b.cols, b.rows, cells, b.clusters, b.counts, b.ox, b.oy, b.pitch)
        out.netOrig = orig; out.netOf = netOf; out.nets = nets
        val per = nets.indices.joinToString { j -> "$j:${nets[j]} n=${netOf.count { it == j }} under=${orig.indices.filter { netOf[it] == j && orig[it] >= 0 }.groupingBy { orig[it] }.eachCount().entries.joinToString("/") { "${'A' + it.key}${it.value}" }}" }
        log.append("nets: $per${if (fixed > 0) " (cube colours under nets corrected: $fixed)" else ""}\n")
        return out
    }
    var netDebug = false
    private fun inMask(x: Int, y: Int) = mask.any { m -> x >= m[0] && x <= m[2] && y >= m[1] && y <= m[3] }

    // ------------------------------------------------------------ board grid
    private fun lum(c: Int) = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000

    fun readBoard(img: Img, log: StringBuilder, avoid: List<Pair<Int, Int>> = emptyList()): Board? {
        val x0 = X(BX0); val y0 = Y(BY0); val x1 = X(BX1); val y1 = Y(BY1)
        val W = x1 - x0; val H = y1 - y0
        val border = ArrayList<Rgb>()
        for (i in 0..40) {
            border += Rgb.of(img.c(x0 + 3 + i * (W - 6) / 40, y0 + 3)); border += Rgb.of(img.c(x0 + 3 + i * (W - 6) / 40, y1 - 3))
            border += Rgb.of(img.c(x0 + 3, y0 + 3 + i * (H - 6) / 40)); border += Rgb.of(img.c(x1 - 3, y0 + 3 + i * (H - 6) / 40))
        }
        val br = border.map { it.r }.sorted()[border.size / 2]
        val bgG = border.map { it.g }.sorted()[border.size / 2]
        val bb = border.map { it.b }.sorted()[border.size / 2]
        val fg = BooleanArray(W * H)
        val L = IntArray(W * H)
        var fx0 = W; var fx1 = -1; var fy0 = H; var fy1 = -1
        val cr = X(75)
        val px = img.px; val iw = img.w
        // overlay rectangles in board-local coordinates (+ a few px for the anti-aliased rounded edge)
        val lm = mask.map { m -> intArrayOf(m[0] - x0 - 4, m[1] - y0 - 4, m[2] - x0 + 4, m[3] - y0 + 4) }
            .filter { it[2] > 0 && it[3] > 0 && it[0] < W && it[1] < H }
        for (yy in 0 until H) {
            val rowBase = (y0 + yy).coerceIn(0, img.h - 1) * iw + x0
            val cornerRow = yy < cr || yy >= H - cr
            val rowMask = lm.filter { yy >= it[1] && yy <= it[3] }
            for (xx in 0 until W) {
                val c = px[rowBase + xx]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                L[yy * W + xx] = (r * 299 + g * 587 + b * 114) / 1000
                if (rowMask.isNotEmpty() && rowMask.any { xx >= it[0] && xx <= it[2] }) continue
                if (cornerRow && (xx < cr || xx >= W - cr)) {
                    // rounded wooden border reaches into the corners: skip wood-coloured pixels only (cubes are kept)
                    val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                    val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
                    val hue = if (mx == mn) 0f else if (mx == r) (((g - b).toFloat() / (mx - mn)) * 60f).let { if (it < 0) it + 360f else it } else 99f
                    if (hue in 15f..42f && sat in 0.35f..0.8f && mx in 120..235) continue
                }
                // brightness OR tint differs from the board background (slate/grey-blue cubes are close in brightness)
                if (abs(r - br) + abs(g - bgG) + abs(b - bb) > 60 ||
                    abs((r - g) - (br - bgG)) + abs((b - g) - (bb - bgG)) > 30) {
                    fg[yy * W + xx] = true
                    if (xx < fx0) fx0 = xx; if (xx > fx1) fx1 = xx; if (yy < fy0) fy0 = yy; if (yy > fy1) fy1 = yy
                }
            }
        }
        if (fx1 < 0 || (fx1 - fx0) < 20) { log.append("no fg\n"); return null }

        val px_: Float; val phx: Float; val py_: Float; val phy: Float
        if (gPx > 0f && gFrames < 40) {
            px_ = gPx; phx = gPhx; py_ = gPy; phy = gPhy; gFrames++
        } else {
            val sx = FloatArray(W); val sy = FloatArray(H)
            val d = 3
            for (yy in d until H - d) for (xx in d until W - d) {
                val i = yy * W + xx
                if (!fg[i]) continue
                val l = L[i]
                if (l < min(L[i - d], L[i + d]) - 25) sx[xx] += 1f
                if (l < min(L[i - d * W], L[i + d * W]) - 25) sy[yy] += 1f
            }
            var a = bestPitch(sx, fx0, fx1); var b = bestPitch(sy, fy0, fy1)
            // cubes are square: if one axis locked onto a multiple of the pitch (every 2nd seam), use the other axis
            if (a.first > b.first * 1.35f) { log.append("pitch X=%.2f looks like a multiple of Y=%.2f\n".format(a.first, b.first)); a = b.first to (a.second % b.first) }
            else if (b.first > a.first * 1.35f) { log.append("pitch Y=%.2f looks like a multiple of X=%.2f\n".format(b.first, a.first)); b = a.first to (b.second % a.first) }
            // cubes never move inside a level: once a grid is known, a re-estimate from a sparse board
            // (only a few cubes left) is unreliable — keep the known grid unless the new one is well supported
            val sparse = fx1 - fx0 < 8 * a.first || fy1 - fy0 < 8 * b.first
            val drift = gPx > 0f && (abs(a.first - gPx) > 0.06f * gPx || abs(b.first - gPy) > 0.06f * gPy)
            if (gPx > 0f && (sparse || drift)) {
                px_ = gPx; phx = gPhx; py_ = gPy; phy = gPhy; gFrames = 0
                log.append("pitch re-estimate X=%.2f Y=%.2f ignored (sparse=$sparse drift=$drift) -> keep %.2f\n".format(a.first, b.first, gPx))
            } else {
                px_ = a.first; phx = a.second; py_ = b.first; phy = b.second
                if (fx1 - fx0 > 4 * px_ && fy1 - fy0 > 4 * py_) { gPx = px_; gPhx = phx; gPy = py_; gPhy = phy; gFrames = 0 }
                log.append("pitch computed X=%.2f/%.2f Y=%.2f/%.2f\n".format(px_, phx, py_, phy))
            }
        }
        val pitch = (px_ + py_) / 2f
        if (pitch < 9f) return null      // v2.04: L57 (46 cubes wide) has a 14.7 px pitch
        // ---- lattice anchor: cell keys stay the same while the pitch is re-measured every 40 frames
        if (mReads == 0 || mAx == 0f) { mAx = x0 + phx + 0.5f * px_; mAy = y0 + phy + 0.5f * py_ }
        run {
            // where does the current phase put cell centres relative to the anchor lattice?
            val fx = ((x0 + phx + 0.5f * px_ - mAx) / px_).let { it - it.roundToInt() }
            val fy = ((y0 + phy + 0.5f * py_ - mAy) / py_).let { it - it.roundToInt() }
            if (abs(fx) > 0.3f || abs(fy) > 0.3f) {
                log.append("grid phase moved off the remembered lattice (%.2f, %.2f cells): forgetting the cubes\n".format(fx, fy))
                resetCells(); mAx = x0 + phx + 0.5f * px_; mAy = y0 + phy + 0.5f * py_
            }
        }
        if (boardFrozen) {
            log.append("cells: frozen (ad check) - board memory not updated\n")
            return if (mCube.isEmpty()) null else memoryBoard(px_, py_, pitch)
        }
        // establish over ≥ 2 reads, until two reads in a row see the same number of cubes (the board may still be
        // popping in when the level opens); at most 10 reads
        val establishing = mReads < 2 || (mReads < 10 && !mSettled)
        // local lattice index range: what is visible now + what we remember + what the overlay hides
        var c0 = floor((fx0 - phx) / px_).toInt(); var c1 = floor((fx1 - phx) / px_).toInt()
        var r0 = floor((fy0 - phy) / py_).toInt(); var r1 = floor((fy1 - phy) / py_).toInt()
        fun localC(kc: Int) = ((mAx + kc * px_ - x0 - phx) / px_ - 0.5f).roundToInt()
        fun localR(kr: Int) = ((mAy + kr * py_ - y0 - phy) / py_ - 0.5f).roundToInt()
        for (k in mCube.keys + mPending) {
            val kr = (k / 4000L - 1000L).toInt(); val kc = (k % 4000L - 1000L).toInt()
            val lc = localC(kc); val lr = localR(kr)
            if (lc < c0) c0 = lc; if (lc > c1) c1 = lc; if (lr < r0) r0 = lr; if (lr > r1) r1 = lr
        }
        if (establishing) for (m in lm) {
            c0 = min(c0, floor((max(m[0], 0) - phx) / px_).toInt()); c1 = max(c1, floor((min(m[2], W - 1) - phx) / px_).toInt())
            r0 = min(r0, floor((max(m[1], 0) - phy) / py_).toInt()); r1 = max(r1, floor((min(m[3], H - 1) - phy) / py_).toInt())
        }
        val cols = c1 - c0 + 1; val rows = r1 - r0 + 1
        if (cols <= 0 || rows <= 0 || cols > 80 || rows > 80) return null
        val inner = (0.28f * pitch).roundToInt().coerceAtLeast(3)
        var visible = 0
        var occl = 0; var rejected = 0; var adopted = 0; var cleared = 0; var added = 0
        val rejectedAt = ArrayList<String>()
        for (r in 0 until rows) for (c in 0 until cols) {
            val cx = (phx + (c0 + c + 0.5f) * px_).roundToInt()
            val cy = (phy + (r0 + r + 0.5f) * py_).roundToInt()
            if (cx < 0 || cy < 0 || cx >= W || cy >= H) continue
            val kc = ((x0 + cx - mAx) / px_).roundToInt(); val kr = ((y0 + cy - mAy) / py_).roundToInt()
            val k = key(kr, kc)
            // ---- occluded: under our overlay, or next to a jelly riding the belt -> keep what we know
            val hp = pitch / 2f
            val underMask = lm.any { cx + hp >= it[0] && cx - hp <= it[2] && cy + hp >= it[1] && cy - hp <= it[3] }
            val nearBeltJelly = avoid.any { (ax, ay) -> abs(x0 + cx - ax) < X(85) && abs(y0 + cy - ay) < X(95) }
            if (underMask || nearBeltJelly) {
                if (establishing && k !in mEver) mPending += k
                if (k in mCube) occl++
                continue
            }
            var n = 0; var kk = 0
            for (yy in cy - inner..cy + inner step 2) for (xx in cx - inner..cx + inner step 2) {
                if (xx !in 0 until W || yy !in 0 until H) continue
                n++; if (fg[yy * W + xx]) kk++
            }
            var n2 = 0; var k2 = 0
            val ly0 = cy + (0.22f * py_).roundToInt(); val ly1 = cy + (0.40f * py_).roundToInt()
            for (yy in ly0..ly1) for (xx in cx - inner..cx + inner step 2) {
                if (xx !in 0 until W || yy !in 0 until H) continue
                n2++; if (fg[yy * W + xx]) k2++
            }
            var col: Rgb? = null
            if (n > 0 && kk.toFloat() / n > 0.75f && n2 > 0 && k2.toFloat() / n2 > 0.6f) {
                val cc = patch(img, x0 + cx, y0 + cy - (0.08f * pitch).roundToInt(), (0.22f * pitch).roundToInt().coerceAtLeast(2), 1, true)
                // in the corners the rounded wooden border / its shadow can look like a cube: drop wood-coloured or dull dark cells
                val cz = X(95)
                val inCorner = (cx < cz || cx > W - cz) && (cy < cz || cy > H - cz)
                val wood = cc.hue in 15f..42f && cc.sat in 0.3f..0.85f && cc.v in 0.45f..0.92f
                val shadow = cc.sat < 0.22f && cc.v < 0.5f
                if (!(inCorner && (wood || shadow))) col = cc
            }
            if (col != null) {
                visible++
                when {
                    k in mCube -> {
                        mEmpty.remove(k)                                  // still there; colour stays as first seen…
                        // …unless a launch missed it (v2.11): then the live colour, when clearly different, replaces it
                        recheck.remove(k)?.let {
                            val old = mCube[k]!!
                            if (old.dist(col) > 45) { mCube[k] = col; recoloured += "r${kr}c$kc $old->$col" }
                            else rechecked += "r${kr}c$kc $old~$col"
                        }
                    }
                    establishing -> { mCube[k] = col; mEver += k; mPending -= k; added++ }
                    k in mPending -> { mCube[k] = col; mEver += k; mPending -= k; adopted++ }
                    else -> { rejected++; if (rejectedAt.size < 8) rejectedAt += "r${kr}c$kc" }
                }
            } else {
                if (k in mCube) {
                    val e = (mEmpty[k] ?: 0) + 1
                    // a cube is gone after 2 empty reads in a row (one bad frame must not clear it for good)
                    if (e >= 2 || establishing) { mCube.remove(k); mEmpty.remove(k); cleared++ } else mEmpty[k] = e
                } else if (!establishing) mPending -= k                 // was hidden at the start, empty now: never a cube
            }
        }
        if (establishing && mPrevVisible >= 0 && abs(visible - mPrevVisible) <= 3) mSettled = true
        mPrevVisible = visible
        mReads++
        // safety net: a whole new board without passing the WIN / level-start screen (should not happen) shows as
        // many rejected cells frame after frame -> start over from this board
        val many = max(40, mEver.size / 5)
        if (!establishing && rejected >= many) {
            mRejectStreak++
            if (mRejectStreak >= 6) {
                log.append("board: $rejected new cubes for $mRejectStreak reads -> a different board, re-establishing\n")
                resetCells()
                return readBoard(img, log, avoid)
            }
        } else mRejectStreak = 0
        if (rechecked.isNotEmpty()) { log.append("cells: re-read after a miss, colour confirmed: ${rechecked.take(6)}\n"); rechecked.clear() }
        if (recheck.isNotEmpty()) {
            // a cube that is no longer in the memory was cleared before the jelly got there (another jelly hit it first)
            val gone = recheck.keys.filter { it !in mCube }
            if (gone.isNotEmpty()) { log.append("cells: ${gone.size} missed cube(s) already cleared (hit by another jelly first): ${gone.take(4).map { "r${it / 4000L - 1000L}c${it % 4000L - 1000L}" }}\n"); gone.forEach { recheck.remove(it) } }
            if (recheck.isNotEmpty()) log.append("cells: ${recheck.size} missed cube(s) not visible yet, re-read pending\n")
        }
        if (recoloured.isNotEmpty()) { log.append("cells: re-read after a miss, recoloured ${recoloured.size}: ${recoloured.take(6)}\n"); BotLog.add("board memory: ${recoloured.size} cube(s) recoloured after a miss ${recoloured.take(6)}"); recoloured.clear() }
        if (rejected > 0 || adopted > 0 || occl > 0 || establishing)
            log.append("cells: live=${mCube.size} occluded=$occl pending=${mPending.size} +new=$added adopted=$adopted cleared=$cleared ignored=$rejected${if (rejectedAt.isNotEmpty()) " $rejectedAt" else ""}${if (establishing) " (establishing, read ${mReads}${if (mSettled) ", settled" else ""})" else ""}\n")
        if (mCube.isEmpty()) return null
        return memoryBoard(px_, py_, pitch)
    }

    /** the board = the remembered cubes */
    private var lastKr0 = 0; private var lastKc0 = 0; private var lastPx = 0f; private var lastPy = 0f
    private fun memoryBoard(px_: Float, py_: Float, pitch: Float): Board {
        var kr0 = Int.MAX_VALUE; var kr1 = Int.MIN_VALUE; var kc0 = Int.MAX_VALUE; var kc1 = Int.MIN_VALUE
        for (k in mCube.keys) {
            val kr = (k / 4000L - 1000L).toInt(); val kc = (k % 4000L - 1000L).toInt()
            kr0 = min(kr0, kr); kr1 = max(kr1, kr); kc0 = min(kc0, kc); kc1 = max(kc1, kc)
        }
        lastKr0 = kr0; lastKc0 = kc0; lastPx = px_; lastPy = py_
        val nc = kc1 - kc0 + 1; val nr = kr1 - kr0 + 1
        val clusters = ArrayList<Rgb>(); val sums = ArrayList<LongArray>()
        val out = IntArray(nc * nr) { -1 }
        for (kr in kr0..kr1) for (kc in kc0..kc1) {
            val p = mCube[key(kr, kc)] ?: continue
            var best = -1
            for ((j, c) in clusters.withIndex()) if (sameCluster(p, c)) { best = j; break }
            if (best < 0) { clusters += p; sums += longArrayOf(0, 0, 0, 0); best = clusters.size - 1 }
            out[(kr - kr0) * nc + (kc - kc0)] = best
            val sm = sums[best]; sm[0] += p.r.toLong(); sm[1] += p.g.toLong(); sm[2] += p.b.toLong(); sm[3]++
        }
        val means = sums.map { Rgb((it[0] / it[3]).toInt(), (it[1] / it[3]).toInt(), (it[2] / it[3]).toInt()) }
        val counts = IntArray(means.size)
        out.forEach { if (it >= 0) counts[it]++ }
        return Board(nc, nr, out, means, counts, mAx + (kc0 - 0.5f) * px_, mAy + (kr0 - 0.5f) * py_, pitch)
    }

    private fun sameCluster(a: Rgb, b: Rgb): Boolean {
        if (a.dist(b) < 40) return true
        if (a.chromatic != b.chromatic) return false
        // v2.04 (log 080957, L57 alpaca): white (#f0f0f0) and pale blue-grey (#a8c0d8, sat 0.22 = "not chromatic") cubes
        // were one cluster of 899. Two near-grey colours with a clearly different blue tint are different colours.
        if (!a.chromatic && abs((a.b - a.r) - (b.b - b.r)) > 28) return false
        // cubes of one colour vary in brightness (3D shading), so brightness tolerance must stay generous
        // sky blue (#05a7d9) and turquoise (#27edff) are both used and only ~8° of hue apart: tighter in that band
        val hueTol = if (a.hue in 170f..215f && b.hue in 170f..215f) 5f else 14f
        return if (a.chromatic) Rgb.hueDiff(a.hue, b.hue) < hueTol && abs(a.sat - b.sat) < 0.22f && abs(a.v - b.v) < 0.3f
        else abs(a.v - b.v) < 0.25f
    }

    /** Coarse-to-fine search for seam pitch and phase. Returns pitch, phase. */
    private fun bestPitch(prof: FloatArray, lo: Int, hi: Int): Pair<Float, Float> {
        val sm = FloatArray(prof.size)
        for (i in prof.indices) sm[i] = prof[i] * 2 + (if (i > 0) prof[i - 1] else 0f) + (if (i < prof.size - 1) prof[i + 1] else 0f)
        // tolerant profile for the coarse pass: max over ±2 px so a slightly-off pitch still hits the seams
        val tol = FloatArray(sm.size) { i -> var m = 0f; for (k in -2..2) { val j = i + k; if (j in sm.indices && sm[j] > m) m = sm[j] }; m }
        fun eval(p: Float, prof2: FloatArray, phStep: Float): Pair<Float, Float> {
            var bestPh = 0f; var bestMean = -1f
            var ph = 0f
            while (ph < p) {
                var sum = 0f; var n = 0
                var t = ph + floor((lo - ph) / p) * p
                while (t <= hi + p) { val ti = t.roundToInt(); if (ti in prof2.indices) { sum += prof2[ti]; n++ }; t += p }
                if (n >= 2) { val m = sum / n; if (m > bestMean) { bestMean = m; bestPh = ph } }
                ph += phStep
            }
            return bestMean to bestPh
        }
        val coarse = ArrayList<Pair<Float, Float>>()   // p, mean
        var p = 10f      // v2.04 (log 080957, L57): was 16 -> a 14.7 px board locked onto every 2nd seam (29.5)
        while (p <= 70f) { coarse += p to eval(p, tol, 2f).first; p += 0.2f }
        val top = coarse.maxOf { it.second }
        val pick = coarse.filter { it.second >= 0.8f * top }.minBy { it.first }.first
        var bp = pick; var bm = -1f; var bph = 0f
        var q = pick - 0.4f
        while (q <= pick + 0.4f) { val (m, ph) = eval(q, sm, 0.5f); if (m > bm) { bm = m; bp = q; bph = ph }; q += 0.05f }
        return bp to bph
    }

    /** Reads "n/5" on the conveyor counter: returns free belt slots, or null. Used by the OCR helper. */
    /**
     * v1.81: belt seats can be 5 or 6 (user 11/30: the "+1" booster adds a seat; the counter then shows n/6). The total
     * is taken from the counter, but a NEW total only after 3 reads in a row agree (one misread must not hand the
     * planner a seat that doesn't exist); until then a read with another total counts as unreadable.
     */
    @Volatile var seatCap = 5; private set
    private var capCand = 0; private var capCandN = 0
    fun acceptCounter(c: Pair<Int, Int>?, log: StringBuilder? = null): Pair<Int, Int>? {
        c ?: return null
        if (c.second == seatCap) { capCandN = 0; return c }
        // 5 normally, 6 with the booster; 8/9 would be a misread 6 (never adopt those)
        if (c.second !in 4..7) { log?.append("counter total ${c.second}: not a plausible seat count -> ignored\n"); return null }
        if (c.second == capCand) capCandN++ else { capCand = c.second; capCandN = 1 }
        if (capCandN >= 3) {
            log?.append("SEATS: belt counter now shows ${c.second} seats (was $seatCap)\n")
            BotLog.add("SEATS: belt has ${c.second} seats now (was $seatCap)")
            seatCap = c.second; capCandN = 0; return c
        }
        log?.append("counter total ${c.second} != $seatCap seats (${capCandN}/3 reads) -> ignored for now\n")
        return null
    }
    /** quick path: no voting, only reads that match the known total */
    fun counterOk(c: Pair<Int, Int>?) = c != null && c.second == seatCap

    fun counterBox(): IntArray = intArrayOf(X(COUNTER[0]), Y(COUNTER[1]), X(COUNTER[2]), Y(COUNTER[3]))

    /**
     * A popup's close button: a red round button (about 70–160 px) with a white X in the middle.
     * Only used on screens we do not otherwise recognise. Green buttons on unknown popups are never tapped.
     */
    fun findCloseX(img: Img, log: StringBuilder): Pair<Int, Int>? {
        val st = 4
        val gw = img.w / st; val y0 = Y(100); val gh = (minOf(img.h - X(300), Y(1800)) - y0) / st
        if (gh <= 0) return null
        val m = BooleanArray(gw * gh)
        for (yy in 0 until gh) for (xx in 0 until gw) {
            val p = Rgb.of(img.c(xx * st, y0 + yy * st))
            m[yy * gw + xx] = (p.hue >= 345f || p.hue <= 12f) && p.sat > 0.55f && p.v > 0.55f
        }
        val seen = BooleanArray(m.size); val q = IntArray(m.size)
        var best: Pair<Int, Int>? = null; var bestY = Int.MAX_VALUE   // (holds the best area once one is found)
        for (i in m.indices) {
            if (!m[i] || seen[i]) continue
            var h = 0; var t = 0; q[t++] = i; seen[i] = true
            var ax = gw; var bx = 0; var ay = gh; var by = 0
            while (h < t) {
                val k = q[h++]; val kx = k % gw; val ky = k / gw
                if (kx < ax) ax = kx; if (kx > bx) bx = kx; if (ky < ay) ay = ky; if (ky > by) by = ky
                for ((dx, dy) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val nx = kx + dx; val ny = ky + dy
                    if (nx !in 0 until gw || ny !in 0 until gh) continue
                    val j = ny * gw + nx
                    if (m[j] && !seen[j]) { seen[j] = true; q[t++] = j }
                }
            }
            val w = (bx - ax + 1) * st; val hh = (by - ay + 1) * st
            if (w !in X(60)..X(170) || hh !in X(60)..X(170)) continue
            val aspect = w.toFloat() / hh
            if (aspect !in 0.75f..1.33f) continue
            val fill = t * st * st.toFloat() / (w * hh)
            if (fill !in 0.35f..0.9f) continue
            val cx = (ax + bx) / 2 * st; val cy = y0 + (ay + by) / 2 * st
            var white = 0; var n = 0
            for (yy in cy - X(18)..cy + X(18) step 3) for (xx in cx - X(18)..cx + X(18) step 3) {
                val p = Rgb.of(img.c(xx, yy)); n++; if (p.v > 0.85f && p.sat < 0.2f) white++
            }
            if (white < n * 0.15f) continue
            // the biggest red button wins (small red icons like the lives heart in the top bar are not it)
            // v2.01: a red X in the top-right corner (the "Jelly Journey" offer, y ≈ 187) is fine; elsewhere above y 280 small red
            // icons (the lives heart in the top bar) are not a close button
            if ((cy < X(280) && !(cx > X(880) && cy > X(110))) || cy > X(1450)) continue
            val area = w * hh
            if (area > bestY || bestY == Int.MAX_VALUE) { bestY = area; best = cx to cy }
        }
        if (best != null) log.append("close-X at $best\n")
        return best
    }

    // ------------------------------------------------------------ tutorial glove
    private fun findGloveTap(img: Img, log: StringBuilder): Pair<Int, Int>? {
        val st = 3
        val gx0 = 0; val gy0 = Y(1300); val gw = img.w / st; val gh = (min(img.h, Y(2380)) - gy0) / st
        if (gh <= 0) return null
        val m = BooleanArray(gw * gh)
        for (yy in 0 until gh) for (xx in 0 until gw) {
            val c = img.c(gx0 + xx * st, gy0 + yy * st)
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            m[yy * gw + xx] = r > 215 && g > 215 && b > 215 && max(r, max(g, b)) - min(r, min(g, b)) < 30
        }
        val seen = BooleanArray(m.size)
        var best: IntArray? = null; var bestN = 0
        val q = IntArray(m.size)
        for (i in m.indices) {
            if (!m[i] || seen[i]) continue
            var h = 0; var t = 0; q[t++] = i; seen[i] = true
            while (h < t) {
                val k = q[h++]; val kx = k % gw; val ky = k / gw
                for ((ddx, ddy) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val nx = kx + ddx; val ny = ky + ddy
                    if (nx !in 0 until gw || ny !in 0 until gh) continue
                    val j = ny * gw + nx
                    if (m[j] && !seen[j]) { seen[j] = true; q[t++] = j }
                }
            }
            if (t > bestN) { bestN = t; best = q.copyOf(t) }
        }
        if (best == null || bestN < 350) { log.append("glove none ($bestN)\n"); return null }
        var cx = 0.0; var cy = 0.0
        for (k in best) { cx += k % gw; cy += k / gw }
        cx /= bestN; cy /= bestN
        var far = 0.0; var fx = 0; var fy = 0
        for (k in best) { val dd = hypot(k % gw - cx, k / gw - cy); if (dd > far) { far = dd; fx = k % gw; fy = k / gw } }
        val dirx = (fx - cx) / far; val diry = (fy - cy) / far
        val tx = (gx0 + fx * st + dirx * X(60)).roundToInt()
        val ty = (gy0 + fy * st + diry * X(60)).roundToInt()
        val targets = ArrayList<Pair<Int, Int>>()
        HOLDER_X.forEach { targets += X(it) to Y(HOLDER_Y) }
        intArrayOf(259, 352, 447, 540, 634, 728, 822).forEach { targets += X(it) to Y(DECK_Y) }
        intArrayOf(203, 428, 652, 877).forEach { targets += X(it) to Y(2245) }
        val near = targets.minBy { hypot((it.first - tx).toDouble(), (it.second - ty).toDouble()) }
        val dn = hypot((near.first - tx).toDouble(), (near.second - ty).toDouble())
        log.append("glove n=$bestN tip=(${gx0 + fx * st},${gy0 + fy * st}) ext=($tx,$ty) near=$near d=${dn.roundToInt()}\n")
        return if (dn < X(130)) near else tx to ty
    }
}
