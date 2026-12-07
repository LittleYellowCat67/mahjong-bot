package com.mujie.jellybot

import kotlin.math.abs
import kotlin.math.min

data class Decision(val tapX: Int, val tapY: Int, val reason: String, val jelly: Jelly?, val willReturn: Boolean, val columns: List<Int> = emptyList())

object Sim {
    /**
     * One lap for a group riding together (all linked jellies travel as one train).
     * The belt moves one cell per tick and each jelly fires once per tick, i.e. once per lane:
     * bottom (left→right, shoots up), right (bottom→top, shoots left),
     * top (right→left, shoots down), left (top→bottom, shoots right).
     * A shot only lands if the first cube in that lane has the jelly's colour.
     * Returns remaining ammo per jelly; [grid] is modified in place.
     */
    fun lap(b: Board, clusters: IntArray, ammo0: IntArray, grid: IntArray): IntArray = lapFrom(b, clusters, ammo0, grid, 0)

    /** lanes in one lap: bottom columns, right rows, top columns, left rows */
    fun laneCount(b: Board) = 2 * (b.cols + b.rows)

    /**
     * v1.99 (review): the rest of a lap, starting at lane [fromLane] (0 = the launcher). A jelly already riding has
     * passed the lanes before its position: re-running the whole lap fired at cubes it had already hit or passed.
     */
    fun lapFrom(b: Board, clusters: IntArray, ammo0: IntArray, grid: IntArray, fromLane: Int): IntArray {
        val ammo = ammo0.copyOf()
        val C = b.cols; val R = b.rows
        // each member passes the lane one tick after the previous one, so it re-finds the first cube
        fun lane(find: () -> Int) {
            for (k in clusters.indices) {
                if (ammo[k] <= 0) continue
                val idx = find()
                if (idx >= 0 && grid[idx] == clusters[k]) { grid[idx] = -1; ammo[k]-- }
            }
        }
        var li = 0
        for (c in 0 until C) { if (li++ >= fromLane) lane { var r = R - 1; while (r >= 0 && grid[r * C + c] < 0) r--; if (r >= 0) r * C + c else -1 } }
        for (r in R - 1 downTo 0) { if (li++ >= fromLane) lane { var c = C - 1; while (c >= 0 && grid[r * C + c] < 0) c--; if (c >= 0) r * C + c else -1 } }
        for (c in C - 1 downTo 0) { if (li++ >= fromLane) lane { var r = 0; while (r < R && grid[r * C + c] < 0) r++; if (r < R) r * C + c else -1 } }
        for (r in 0 until R) { if (li++ >= fromLane) lane { var c = 0; while (c < C && grid[r * C + c] < 0) c++; if (c < C) r * C + c else -1 } }
        return ammo
    }

    /** number of exposed cubes per cluster (first cube of every lane, counted once) */
    fun exposed(b: Board, grid: IntArray, nClusters: Int): IntArray {
        val seen = BooleanArray(grid.size); val out = IntArray(nClusters)
        val C = b.cols; val R = b.rows
        fun add(i: Int) { if (i >= 0 && !seen[i]) { seen[i] = true; val v = grid[i]; if (v in 0 until nClusters) out[v]++ } }
        for (c in 0 until C) { var r = R - 1; while (r >= 0 && grid[r * C + c] < 0) r--; if (r >= 0) add(r * C + c) }
        for (r in 0 until R) { var c = C - 1; while (c >= 0 && grid[r * C + c] < 0) c--; if (c >= 0) add(r * C + c) }
        for (c in 0 until C) { var r = 0; while (r < R && grid[r * C + c] < 0) r++; if (r < R) add(r * C + c) }
        for (r in 0 until R) { var c = 0; while (c < C && grid[r * C + c] < 0) c++; if (c < C) add(r * C + c) }
        return out
    }
}

/**
 * A jelly seen in an earlier attempt of this level, deeper than the screen shows (from LevelMemory).
 * v2.32 [verified]: its colour was confirmed by a clean read (front row / settled Claw view, with its number).
 */
class FutureJelly(val color: Rgb, val ammo: Int?, val links: List<Pair<Int, Int>>, val verified: Boolean = true)  // links: (column, relative row)

/** v2.32: numbers of the last decide() for the DECISION log event (search size, pruning, solver, candidates) */
class SearchStats {
    var rootMoves = 0; var nodes = 0; var depth = 0; var pruned = 0; var timeCapped = false; var ms = 0L
    var solver = "-"; var solverSims = 0; var solverMs = 0L
    var repaired = 0
    val cands = ArrayList<String>()
    fun reset() { rootMoves = 0; nodes = 0; depth = 0; pruned = 0; timeCapped = false; ms = 0; solver = "-"; solverSims = 0; solverMs = 0; repaired = 0; cands.clear() }
}

/**
 * Beam-search planner. Simulates sequences of launches (each a full lap), tracking the board,
 * the holder (5 slots; a group returns as a whole if any member still has ammo) and the deck
 * columns (front, second row, plus anything remembered from previous attempts).
 * Executes only the first move of the best plan, then re-plans on the next frame.
 */
class Planner(var lapMs: Long = 9000L) {
    var beamWidth = 160
    var maxDepth = 24

    private class Launch(var t: Long, var clusters: IntArray, val ammo: IntArray?, val left: IntArray?, val willReturn: Boolean) {
        /** real colours: cluster numbers are re-assigned every frame, so they are re-derived from these */
        var colors: List<Rgb> = emptyList()
        var predHits: Int? = null
        /** v2.11: screen centres of the cubes this launch was expected to hit (re-checked by the analyzer on a miss) */
        var predCells: List<Pair<Float, Float>> = emptyList()
        /** v2.12 shadow: hits TimedSim predicted for this launch (with everything else on the belt) */
        var tsimHits: Int? = null
        val size get() = clusters.size
        /** reserves holder slots until it comes back (or times out) */
        var reserved = willReturn
        override fun toString() = "L(${clusters.joinToString("+")} a=${ammo?.joinToString("+") ?: "?"}${if (reserved) " RES" else ""} ${((System.currentTimeMillis() - t) / 100) / 10.0}s)"
    }
    private var holderPrev = -1
    private val arrivedPool = ArrayList<Int>()
    /** colour-signature of a group that came back with 0 hits, and the board total at that time */
    private val noHit = HashMap<String, Int>()
    /** this colour went round the belt and hit nothing on the current board (a logic / vision error) */
    fun isNoHit(c: Rgb) = noHit.keys.any { k -> k.split("+").any { part ->
        val v = part.split(","); v.size == 3 && kotlin.math.abs(v[0].toInt() * 12 - c.r) < 30 && kotlin.math.abs(v[1].toInt() * 12 - c.g) < 30 && kotlin.math.abs(v[2].toInt() * 12 - c.b) < 30 } }
    /** set when reality disagrees with the board model -> the bot re-measures the grid */
    var gridSuspect = false
    private val holderSince = LongArray(5)
    private val holderSigPrev = arrayOfNulls<String>(5)
    private val returnSamples = ArrayList<Long>()
    val lapEstimate: Long get() = when {
        beltSpeed > 0f -> (Belt.length / beltSpeed * 1.15f).toLong().coerceIn(3000, 30000)     // measured on screen
        returnSamples.isEmpty() -> lapMs
        else -> (returnSamples.max() * 1.3).toLong().coerceIn(4000, 30000)
    }
    private val lapSamples = ArrayList<Long>()
    val measuredLapMs: Long? get() = if (lapSamples.size >= 2) lapSamples.sorted()[lapSamples.size / 2] else null
    private val launches = ArrayList<Launch>()
    private var lastTapKey: String? = null
    /** v1.56: set by BotService when the system reported the gesture as cancelled. A tap that never reached the
     *  game says nothing about the jelly, so it must not ban the move (log 091402: the best move D01 was banned,
     *  then D00, then D02, until the bot fired D03 which hits nothing). */
    @Volatile var lastTapCancelled = false
    private var lastTapAt = 0L
    private var lastTapBelt = 0
    /** v2.05: the seats a tap that just worked has taken, until the counter shows them (the counter lags ~0.5–1 s) */
    private var effAt = -100_000L; private var effBefore = 0; private var effSize = 0
    private var lastReflexAt = 0L
    private var lastTapD2: Rgb? = null
    private var lastStateSig = ""
    /** what the last tap should make disappear: deck column x or holder slot index, with that jelly's signature */
    private var lastTapX = -1; private var lastTapHolder = -1; private var lastTapSig = ""; private var lastTapColor = Rgb(0, 0, 0)
    private var lastTapAmmo: Int? = null
    private var lastTapRevive = -1
    /**
     * the jelly now at the tapped spot is the one we tapped (colour within flicker, same printed number).
     * v1.72: log 135414 — D00 cyan 20 (rope hidden behind a cloth) was tapped 4 times: the idle wobble shifts the
     * digits by a pixel, the exact digit bit pattern changed, so every dead tap looked like "it left". Now: the
     * OCR'd number when both reads have one, else the digit pattern with a few bits of tolerance.
     */
    private fun sameAsTapped(j: Jelly): Boolean {
        if (j.color.dist(lastTapColor) >= 45) return false
        val a0 = lastTapAmmo; val a1 = j.ammo
        if (a0 != null && a1 != null) return a0 == a1
        return sigClose(j.numSig, lastTapSig)
    }
    private fun sigClose(a: String, b: String): Boolean {
        if (a.length != b.length) return a == b
        var d = 0; var ones = 0
        for (i in a.indices) { if (a[i] != b[i]) d++; if (a[i] == '1' || b[i] == '1') ones++ }
        return d <= maxOf(3, ones / 4)
    }
    private var lastCols: List<Int> = emptyList()
    private val banned = HashMap<String, Pair<String, Long>>()
    private val banSeats = HashMap<String, Int>()
    /** v1.75: no cube cleared for a long time (read by BotService: play the rainbow drop as a joker) */
    var stalledNow = false
    /** v1.90: how long nothing has been cleared (ms) */
    var stalledFor = 0L
    /** v1.91: best hits of a move that only waits for seats / room (0 = nothing at all could hit) */
    var blockedHitMax = 0; private set
    /**
     * v1.76 SEAT WAIT (log 150650, L32): the purple triple that opens the frame around the pink cubes needed 3 seats;
     * for 45 s the belt never had more than 2 free because returning jellies (a pink+yellow twin, singles hitting 0–2)
     * were re-sent every lap. Every pink jelly was dead weight until purple went, the holder clogged -> Out of Space.
     * A KEY move (it turns dead holder jellies into live ones, and its line is about as good as the best) that only
     * lacks seats now gets them: no planner launches and no optional re-sends until it fits; forced parking
     * (holder about to overflow) still happens, one seat at a time. Gives up after ~2 laps.
     */
    private class SeatWait(val key: String, val seats: Int, var since: Long, val what: String)
    private var seatWait: SeatWait? = null
    /**
     * v1.77 ROOM WAIT (same game, 14:59:34): the purple triple also didn't fit in the units budget (holder + returning
     * = 6, +3 = 9 > 8), and the bot pulled a green 40 that hit 8 of 40 — one more long-lived unit, so the key never
     * fitted. While a key move waits for room, no NEW may-return deck pull that opens nothing; sure-empty shots and
     * holder relaunches still go (they shrink the count). Same time limit as the seat wait.
     */
    private var roomWait: SeatWait? = null
    private val seatWaitCooldown = HashMap<String, Long>()
    /** seats the planner is waiting for (0 = not waiting): BotService only parks what the holder can't keep */
    private var stallPullAt = -100_000L
    fun seatWaitSeats(now: Long): Int {
        // v2.27: the reservation must outlive the decide() that set it — with a full belt the planner does not run at all
        // (log 200433: 244 frames "belt full", SPAM refilled every freed seat, 2.5 min). Kept while the board is stalled.
        val sp = if (now - stallPullAt < 30_000 && stalledNow) 1 else 0
        val w = seatWait ?: return sp
        if (now - w.since > seatWaitMaxMs()) return sp
        return maxOf(w.seats, sp)
    }
    private fun seatWaitMaxMs() = maxOf(10_000L, lapEstimate * 2)
    private val seatRetry = HashMap<String, Int>()
    /**
     * v2.05 (log 083857, L59, user: "it keeps tugging the rope"): seats a tethered jelly needs at least. A tap that did
     * nothing with k free seats means its group needs k+1 or more (groups are at most 3: user rule). The bot used to
     * retry with any extra seat or whenever a neighbour column moved (12 dead tugs in L59); now a retry waits until
     * that many seats are free, for the rest of the attempt.
     */
    private val tetherNeed = HashMap<String, Int>()
    /** v2.11: screen centres of the cubes one lap of [cls]/[am] would hit on [grid] (grid is not changed) */
    private fun cellsHit(b: Board, cls: IntArray, am: IntArray, grid: IntArray): List<Pair<Float, Float>> {
        val g = grid.copyOf(); Sim.lap(b, cls, am, g)
        val out = ArrayList<Pair<Float, Float>>()
        for (i in g.indices) if (grid[i] >= 0 && g[i] < 0) out += (b.ox + (i % b.cols + 0.5f) * b.pitch) to (b.oy + (i / b.cols + 0.5f) * b.pitch)
        return out
    }
    /**
     * v2.12 (refactor R4, SHADOW — does not change the decision): TimedSim prediction for a launch of [cls]/[am] now, with
     * everything the analyser sees on the belt riding at the same time. Logs it next to the one-lap model.
     */
    private fun shadowTsim(a: Analysis, b: Board, cls: IntArray, am: IntArray, lapHits: Int, holderNow: Int, what: String, log: StringBuilder): Int? = try {
        val sim = TimedSim(b, a.scale, a.yOff, speed)
        val riders = TimedSim.fromBelt(a) + TimedSim.Rider(0f, cls, am, "new")
        // with the bot's re-send behaviour (park at 4, ~200 ms reaction) — an overflow here means returns come faster than
        // the bot can re-send them; and the hits of the new launch over its first lap
        val r = sim.run(b.cells, riders, holderNow, returnGapMs = returnGapMs, horizonMs = 15_000, reparkAt = 4, reactMs = 200, beltCap = beltCapNow)
        val h = r.firstLapHitsOf("new")
        val flag = if (kotlin.math.abs(h - lapHits) >= 3) "  <-- differs" else ""
        log.append("TSIM $what: hits $h (lap model $lapHits), belt riders ${riders.size - 1}, holder peak ${r.peakHolder}, re-sends ${r.resends}${if (r.overflow) " OVERFLOW at ${r.overflowAt / 100 / 10.0}s" else ""}$flag\n")
        h
    } catch (e: Throwable) { log.append("TSIM failed: $e\n"); null }
    /** v2.16: TimedSim may veto a deck pull that alone makes the holder overflow (setting tsimVeto) */
    var tsimVeto = true
    private var vetoKey: String? = null; private var vetoStreak = 0
    /** reason text when the holder overflows with this launch but not without it, else null */
    private fun tsimOverflowOnlyWith(a: Analysis, b: Board, cls: IntArray, am: IntArray, holderNow: Int): String? = try {
        val sim = TimedSim(b, a.scale, a.yOff, speed)
        val belt = TimedSim.fromBelt(a)
        fun go(rs: List<TimedSim.Rider>) = sim.run(b.cells, rs, holderNow, returnGapMs = returnGapMs, horizonMs = 15_000, reparkAt = 4, reactMs = 200, beltCap = beltCapNow)
        val with = go(belt + TimedSim.Rider(0f, cls, am, "new"))
        if (!with.overflow) null else {
            val base = go(belt)
            if (base.overflow) null else "holder would overflow at ${with.overflowAt / 100 / 10.0}s (peak ${with.peakHolder}) with it, not without"
        }
    } catch (e: Throwable) { null }
    /** time between two members of a group landing in the holder (user rule 3: to be learnt, starts small) */
    var returnGapMs = 120L
    private var beltCapNow = 5
    // shadow scoreboard: |predicted − actual| hits per returned launch, one-lap model vs TimedSim
    private var tsimN = 0; private var lapErr = 0; private var tsimErr = 0

    /** v2.11: cubes a launch was predicted to hit but didn't: BotService hands them to the analyzer for a fresh colour read */
    val suspectCells = ArrayList<Pair<Float, Float>>()

    /** v2.07: jelly keys (D02, H1, R3…) whose tap did nothing at this deck front: LevelMemory may then trust a remembered rope */
    fun isTethered(j: Jelly): Boolean = tapKey(j).let { it in tetherNeed || it in banned }
    private fun freeSeats(a: Analysis) = if (a.beltFromCounter) a.beltCap - a.beltCount else -1
    /** columns that advanced because of an effective tap (consumed by LevelMemory) */
    val advancedColumns = ArrayList<Int>()
    var doomedStreak = 0; private set
    var lastDoomed = false; private set
    /** after a loss on this level: wider and deeper search (each attempt costs a heart) */
    var thinkHarder = false
    /** > 0: hard time cap for the beam search (belt moving: decide quickly) */
    var fastMs = 0L
    /** full-level solver: on, time budget for this decision, and whether it found a plan */
    /** this level was lost before: switch strategy to the solver's long plan even with a partial deck */
    var lostBefore = false
    /**
     * Units in play the plan may use. Classic = 5 (the holder). With belt parking, jellies riding the belt
     * don't take holder slots: we keep the holder at ≤ 3 by re-launching whatever comes back (reflex), so
     * up to 8 units (5 on the belt + 3 in the holder) can be in play without an overflow.
     */
    var capTotal = 5
    var useSolver = true; var solveMs = 1200L; var lastSolved = false; private set
    /** judgement weights carried across levels (see Lessons) */
    var deadW = 120.0; var liveW = 25.0; var spareSlot = false
    /** v1.86 evaluation changes (switchable for A/B replays) */
    var mobilityV2 = true; var gradedDead = true; var liquidation = true
    /** best line's evaluation at the last decision (the bot's outlook) */
    var lastBestScore = 0.0; private set

    /**
     * v1.67: colours flicker by a few units between frames (log 122448: the same orange jelly read #ff9f1b / #ff9e1a /
     * #ffa01b). Signatures used to contain the exact colour, so every flicker looked like "the tapped jelly left"
     * (tap counted as a success, deck memory stepped) and the no-effect ban never matched again: D00 was tapped 47
     * times in a row without effect. Signatures now use the colour family (or a coarse bucket).
     */
    private fun ck(c: Rgb): String = Palette.jelly(c) ?: "${(c.r + 16) / 48},${(c.g + 16) / 48},${(c.b + 16) / 48}"
    // v1.72: the OCR'd number when there is one (the digit bit pattern wobbles with the idle animation)
    private fun jsig(j: Jelly) = "${if (j.cloth) "cloth" else if (j.firework) "fw" else ck(j.color)}${j.ammo?.let { "#$it" } ?: j.numSig}"
    private fun stateSig(a: Analysis) =
        (a.holder.map { it?.let { j -> jsig(j) } ?: "-" } + a.deck.map { jsig(it) } + a.revive.map { "R" + jsig(it) }).joinToString("|") +
            "#" + (if (a.beltFromCounter) a.beltCount else -1)
    private fun frontSig(a: Analysis) = a.deck.joinToString("|") { "${it.x / 40}${jsig(it)}" } + "/" +
        a.holder.joinToString("|") { it?.let { j -> jsig(j) } ?: "-" } + "/" + a.revive.joinToString("|") { jsig(it) }
    private fun deckSig(a: Analysis) = a.deck.joinToString("|") { "${it.x / 40}${jsig(it)}" }
    private fun tapKey(j: Jelly) = "${j.key}:${jsig(j)}"

    // ---------------------------------------------------------------- search model
    private class PJ(val cl: Int, val ammo: Int)
    /** holder group; [free] = members waiting in the revive row (v1.75): tappable, but they take no holder slot */
    private class Grp(val m: List<PJ>, val ready: Boolean, val free: Int = 0)
    private class Move(val holderIdx: Int, val deckGroup: Int)    // one of them is -1

    private class Node(
        val grid: IntArray, val holder: List<Grp>, val ptr: IntArray,
        val cleared: Int, val fail: Boolean, val first: Move?, val depth: Int, var score: Double = 0.0,
        val iceLeft: IntArray = IntArray(0), val gone: Int = 0
    ) { var parent: Node? = null; var via: Move? = null; var hits = 0 }

    private lateinit var board: Board
    private lateinit var colEnts: List<List<Int>>   // column -> entry ids (front first)
    private lateinit var entPJ: List<PJ>
    private lateinit var entCol: IntArray
    private lateinit var entGroup: IntArray
    private lateinit var groups: List<List<Int>>    // deck group -> entry ids
    private var entIce = IntArray(0)
    private var hiddenDoubtSig: String? = null       // v1.83: deck front at which seen-only hidden ropes are doubted
    private var hiddenDoubtAt = -100_000L
    /** v1.83: decide() returned null only to doubt a seen-only hidden rope on the next frame (don't throw the rainbow) */
    var hiddenDoubtArmed = false; private set
    private var hiddenHintNow: List<String> = emptyList()
    private var entHidden = BooleanArray(0)
    /** v1.89: deck entry -> net index its scissors cut (-1 = not scissors / unknown net) */
    private var entNet = IntArray(0)
    /** scissors at the front leave by themselves and cut their net */
    private fun cutNets(grid: IntArray, ptr: IntArray, cols: Collection<Int>) {
        for (c in cols) while (ptr[c] < colEnts[c].size && entNet.getOrElse(colEnts[c][ptr[c]]) { -1 } >= 0) {
            val net = entNet[colEnts[c][ptr[c]]]
            for (i in grid.indices) if (grid[i] == NET && board.netOf.getOrElse(i) { -1 } == net) grid[i] = board.netOrig[i]
            ptr[c]++
        }
    }                // entry -> initial ice counter, -1 = normal jelly
    private var nCl = 0

    private fun slots(h: List<Grp>) = h.sumOf { it.m.size - it.free }

    private fun moves(n: Node, root: Boolean, rootOk: (Move) -> Boolean): List<Move> {
        val out = ArrayList<Move>()
        n.holder.forEachIndexed { i, g -> if ((g.ready || !root) && g.m.any { it.ammo > 0 }) out += Move(i, -1) }
        for ((gi, g) in groups.withIndex()) {
            // linked jellies may sit one behind the other in the same column: per column, the group's
            // members must be exactly the next m jellies of that column
            if (g.any { entIce[it] >= 0 || entHidden[it] }) continue   // ice blocks / jellies roped to an unseen partner
            val byCol = g.groupBy { entCol[it] }
            if (byCol.all { (c, es) -> val p = n.ptr[c]; es.size <= colEnts[c].size - p && (0 until es.size).all { k -> colEnts[c][p + k] in es } }) out += Move(-1, gi)
        }
        return if (root) out.filter(rootOk) else out
    }

    private fun apply(n: Node, mv: Move): Node? {
        val members: List<PJ>
        val holder = n.holder.toMutableList()
        val ptr = n.ptr.copyOf()
        if (mv.holderIdx >= 0) { members = holder[mv.holderIdx].m; holder.removeAt(mv.holderIdx) }
        else {
            val g = groups[mv.deckGroup]
            members = g.map { entPJ[it] }
            g.forEach { ptr[entCol[it]]++ }
        }
        var iceLeft = n.iceLeft
        if (mv.deckGroup >= 0 && iceLeft.isNotEmpty()) {
            iceLeft = iceLeft.copyOf()
            val launched = groups[mv.deckGroup].groupingBy { entCol[it] }.eachCount()
            // ice that moves forward ticks once per step
            for ((c, m) in launched) for (k in ptr[c] until colEnts[c].size) { val e = colEnts[c][k]; if (entIce[e] >= 0) iceLeft[e] = maxOf(0, iceLeft[e] - m) }
            // ice (at any row) ticks when a neighbouring column moves forward
            for ((c, _) in launched) for (nc in intArrayOf(c - 1, c + 1)) {
                if (nc !in colEnts.indices || nc in launched) continue
                for (k in ptr[nc] until colEnts[nc].size) { val e = colEnts[nc][k]; if (entIce[e] >= 0) iceLeft[e] = maxOf(0, iceLeft[e] - 1) }
            }
            // at 0 the ice melts into a jelly whose colour we can't know yet -> it stays put in the search
        }
        if (members.any { it.cl < 0 && it.cl != UNKNOWN_CL }) return null
        val grid = n.grid.copyOf()
        if (mv.deckGroup >= 0 && entNet.any { it >= 0 }) cutNets(grid, ptr, groups[mv.deckGroup].map { entCol[it] }.toSet())
        val ammo = members.map { it.ammo }.toIntArray()
        val left = Sim.lap(board, members.map { it.cl }.toIntArray(), ammo, grid)
        val hits = ammo.sum() - left.sum()
        var fail = false
        if (left.any { it > 0 }) {
            // v1.79: relaunching a holder group never adds units (it only rides and comes back), so it can't be the
            // move that overflows: only fail when the count goes UP past the budget (log 155511: holder + returning
            // already over 8 made every holder relaunch "fail" in the search, even the useful ones)
            val after = slots(holder) + members.size
            if (after > capTotal && after > slots(n.holder)) fail = true
            else holder += Grp(members.mapIndexed { i, p -> PJ(p.cl, left[i]) }, true)
        }
        // v1.86: a holder group that empties leaves play for good (one more free slot for the rest of the level)
        val gone = n.gone + (if (mv.holderIdx >= 0 && left.all { it <= 0 }) members.size else 0)
        return Node(grid, holder, ptr, n.cleared + hits, fail, n.first ?: mv, n.depth + 1, iceLeft = iceLeft, gone = gone).also { it.parent = n; it.via = mv; it.hits = hits }
    }

    /**
     * Survival-first evaluation. The scarce resource is the holder, not time:
     *  - a holder group whose colours have NO exposed cube is dead weight (it can only sit there),
     *  - mobility = launch options that would hit something AND fit even if they come back,
     *  - cubes cleared count, but much less than keeping the position playable.
     */
    private fun eval(n: Node): Double {
        if (n.fail) return -1e7 + n.cleared
        val total = n.grid.count { it >= 0 }
        if (total == 0) return 1e6 - n.depth
        val exp = Sim.exposed(board, n.grid, nCl)
        val slots = slots(n.holder)
        val free = capTotal - slots
        var dead = 0; var live = 0; var heavy = 0.0
        for (g in n.holder) {
            val productive = g.m.any { it.cl >= 0 && it.ammo > 0 && exp[it.cl] > 0 }
            if (!productive) { dead += g.m.size; continue }
            live += g.m.size
            // v1.86: "nearly dead" weight. A jelly whose ammo is far above what it can reach (green 40 with 8 exposed
            // cubes, log 150650) sits in the holder for many laps: grade it from liveW toward deadW by how much of its
            // ammo is out of reach right now.
            if (gradedDead) for (p in g.m) if (p.cl >= 0 && p.ammo > 0) {
                val r = min(1.0, exp[p.cl].toDouble() / p.ammo)
                heavy += (deadW - liveW) * HEAVY_K * (1 - r) * (1 - r)
            }
        }
        var mobility = 0
        val mobColours = HashSet<Int>()
        // v1.99 (review): pot counted the same exposed cubes once per jelly of that colour (red 10+20+40 on 5 cubes = 15):
        // now per colour, all its ammo together, capped by the cubes really exposed
        val ammoByCl = IntArray(nCl)
        for (mv in moves(n, false) { true }) {
            val mem = if (mv.holderIdx >= 0) n.holder[mv.holderIdx].m else groups[mv.deckGroup].map { entPJ[it] }
            val hit = mem.sumOf { if (it.cl >= 0 && it.ammo > 0) min(it.ammo, exp[it.cl]) else 0 }
            if (hit <= 0) continue
            for (p in mem) if (p.cl in 0 until nCl && p.ammo > 0) ammoByCl[p.cl] += p.ammo
            val fits = if (mv.holderIdx >= 0) true else mem.size <= free
            if (!fits) continue
            mobility++
            for (p in mem) if (p.cl >= 0 && p.ammo > 0 && exp[p.cl] > 0) mobColours += p.cl
        }
        // v1.86: mobility used to be "+60 per productive move", and every jelly kept in the holder is one more move.
        // Pulling a deck jelly that comes back therefore scored +60 - 25 (live) - 20 (slot) = +15 by itself, and
        // emptying a holder jelly cost 15: the search preferred to stockpile jellies. Now mobility only measures
        // "do we still have options": distinct colours we can shoot at, capped.
        val mob = if (mobilityV2) min(MOB_CAP, mobColours.size) else mobility
        var pot = 0
        for (cl in 0 until nCl) pot += min(ammoByCl[cl], exp[cl])
        // melting ice opens a column (new, unknown jelly): small credit per tick
        var iceTicks = 0
        for (e in n.iceLeft.indices) if (entIce[e] >= 0) iceTicks += entIce[e] - n.iceLeft[e]
        return iceTicks * 12.0 + n.cleared * 4.0 + pot * 1.0 - dead * deadW - live * liveW - heavy + mob * 60.0 + free * 20.0 +
            (if (liquidation) n.gone * LIQ_W else 0.0)
    }


    // ---------------------------------------------------------------- full-level solver
    /*
     * Key observation (monotonicity): removing cubes never hides a cube — it only exposes more. So a launch
     * that hits something and does NOT leave an extra jelly parked in the holder can never make the level
     * harder: relaunching a holder jelly that has targets, or sending a deck jelly that will use up all its
     * ammo. Those are "free" moves and are simply taken (closure), never branched on.
     * The only real decisions are the "costly" ones: pulling a deck jelly that will come back and occupy a
     * slot. That shrinks the game tree from ~50 decisions x 6 options to a few dozen forks with ≤ 4 options,
     * which a depth-first search with memo can finish for the whole level — before the first tap, while
     * the game waits for us.
     */
    private fun isFree(n: Node, c: Node): Boolean = !c.fail && c.hits > 0 && slots(c.holder) <= slots(n.holder)

    /**
     * v1.99 (review, user rule 11/30 "same colour must not share the targets"): a free move that keeps the slot count
     * is only safe when nothing else of its colours could use those cubes. Holder A 10 + B 1 (same colour), 2 targets:
     * A first hits 2 and B never empties; B first empties (one slot less) and A still hits 1.
     */
    private fun noRival(n: Node, mv: Move): Boolean {
        val mine = if (mv.holderIdx >= 0) n.holder[mv.holderIdx].m else groups[mv.deckGroup].map { entPJ[it] }
        val cls = mine.filter { it.ammo > 0 && it.cl >= 0 }.map { it.cl }.toSet()
        if (cls.isEmpty()) return true
        n.holder.forEachIndexed { i, g -> if (i != mv.holderIdx && g.m.any { it.ammo > 0 && it.cl in cls }) return false }
        for (mv2 in moves(n, false) { true }) {
            if (mv2.deckGroup < 0 || mv2.deckGroup == mv.deckGroup) continue
            if (groups[mv2.deckGroup].any { entPJ[it].ammo > 0 && entPJ[it].cl in cls }) return false
        }
        return true
    }

    private fun closure(n0: Node, budget: IntArray): Node {
        var n = n0
        var guard = 0
        while (guard++ < 300) {
            // v1.99: a move that empties a group (one slot less) first; a same-slot move only without a same-colour rival
            var best: Node? = null; var bestEmpties = false
            for (mv in moves(n, false) { true }) {
                val c = apply(n, mv) ?: continue
                budget[0]++
                if (!isFree(n, c)) continue
                val empties = slots(c.holder) < slots(n.holder)
                if (!empties && !noRival(n, mv)) continue
                if (best == null || (empties && !bestEmpties) || (empties == bestEmpties && c.hits > best.hits)) { best = c; bestEmpties = empties }
            }
            n = best ?: break
        }
        return n
    }

    private fun stateKey(n: Node): Long {
        var h = 1469598103934665603L
        fun mix(v: Int) { h = (h xor v.toLong()) * 1099511628211L }
        n.ptr.forEach { mix(it) }; mix(-7)
        n.holder.map { g -> g.m.joinToString(",") { "${it.cl}:${it.ammo}" } }.sorted().forEach { mix(it.hashCode()) }; mix(-9)
        mix(n.grid.contentHashCode()); mix(n.iceLeft.contentHashCode())
        return h
    }

    class SolveResult(val found: Boolean, val firstCostly: Int, val costly: Int, val nodes: Int, val ms: Long, val why: String,
                      val partialFirst: Int = -1, val partialUsed: Int = 0)

    /** firstCostly = deck group to pull at the next costly decision (-1 = none needed / not found) */
    private fun solve(root: Node, timeMs: Long, needBoardEmpty: Boolean, log: StringBuilder): SolveResult {
        val t0 = System.currentTimeMillis()
        val budget = IntArray(1)
        val seen = HashSet<Long>()
        val path = ArrayList<Int>()
        var timedOut = false
        var bestDepth = 0
        var bestUsed = -1; var bestCleared = -1; var bestPath: List<Int> = emptyList()
        fun used(n: Node) = n.ptr.sum()
        fun done(n: Node): Boolean {
            if (n.grid.none { it >= 0 }) return true
            if (needBoardEmpty) return false
            // deck not fully known: surviving every known jelly is the goal for now
            // (a column whose front is ice or an unknown jelly counts as "end of what we know")
            val deckLeft = colEnts.indices.any { c -> val p = n.ptr[c]
                p < colEnts[c].size && entIce[colEnts[c][p]] < 0 && entPJ[colEnts[c][p]].cl >= 0 }
            return !deckLeft
        }
        fun dfs(n0: Node): Boolean {
            if (System.currentTimeMillis() - t0 > timeMs) { timedOut = true; return false }
            val n = closure(n0, budget)
            if (done(n)) return true
            val u = used(n)
            if (u > bestUsed || (u == bestUsed && n.cleared > bestCleared)) { bestUsed = u; bestCleared = n.cleared; bestPath = ArrayList(path) }
            if (!seen.add(stateKey(n))) return false
            if (path.size > bestDepth) bestDepth = path.size
            val opts = ArrayList<Pair<Int, Node>>()
            for (mv in moves(n, false) { true }) {
                if (mv.holderIdx >= 0) continue                        // after closure a holder jelly has no target
                val c = apply(n, mv) ?: continue
                budget[0]++
                if (c.fail) continue
                c.score = eval(c)
                opts += mv.deckGroup to c
            }
            opts.sortByDescending { it.second.score }
            for ((g, c) in opts) {
                path += g
                if (dfs(c)) return true
                path.removeAt(path.size - 1)
                if (timedOut) return false
            }
            return false
        }
        val ok = try { dfs(root) } catch (e: StackOverflowError) { false }
        val ms = System.currentTimeMillis() - t0
        val why = if (ok) "solved" else if (timedOut) "time up (deepest ${bestDepth} pulls)" else "no solution in the model"
        log.append("solver: $why — ${path.size} costly pulls, ${budget[0]} sims, ${seen.size} states, ${ms}ms${if (needBoardEmpty) "" else " (deck not fully known: goal = survive known deck)"}\n")
        if (ok && path.isNotEmpty()) log.append("solver plan: " + path.joinToString(" → ") { g -> groups[g].joinToString("+") { e -> "c${entCol[e]}" } } + "\n")
        if (!ok) log.append("solver: deepest line uses $bestUsed deck jellies (cleared $bestCleared): " + bestPath.joinToString(" → ") { g -> groups[g].joinToString("+") { e -> "c${entCol[e]}" } } + "\n")
        return SolveResult(ok, path.firstOrNull() ?: -1, path.size, budget[0], ms, why, bestPath.firstOrNull() ?: -1, bestUsed)
    }

    // ---------------------------------------------------------------- main
    companion object {
        /** v1.86 eval weights */
        /** v1.91: a chain member we can't see: rides (takes a seat), hits nothing in the model, may come back */
        const val UNKNOWN_CL = -5
        private const val MOB_CAP = 3; private const val HEAVY_K = 0.6; private const val LIQ_W = 30.0
        /**
         * Endgame: every jelly still in the level (holder + belt + deck) fits in the 5 holder slots, so nothing
         * can overflow. The game then stops sending jellies back — they just keep circling — so we launch
         * everything and never wait for a still screen. Only counted when the second deck row is empty
         * (i.e. the visible front row is all that's left), since deeper rows can't be seen reliably.
         */
        fun isEndgame(a: Analysis, onBoardAndHolder: Int): Boolean =
            a.deck2.isEmpty() && onBoardAndHolder + a.deck.size <= 5
    }

    /** OK candidates at the last decision (move keys) and how close the top two were — for learning */
    var lastAltKeys: List<String> = emptyList(); var lastMargin = 1e9
    /** v2.32: search numbers of the last decide() (logged as the DECISION event) */
    val stats = SearchStats()

    fun decide(a: Analysis, now: Long, log: StringBuilder, future: Map<Int, List<FutureJelly>> = emptyMap(),
               avoid: Set<String> = emptySet(), keyOf: (Jelly) -> String = { it.key }): Decision? {
        lastAltKeys = emptyList(); lastMargin = 1e9; hiddenDoubtArmed = false; blockedHitMax = 0; stats.reset()
        val b = a.board ?: return null
        // v1.66: progress watch. Log 121125 (L28): a cyan frame walled in the whole board, the only cyan ammo sat
        // behind a deck jelly, and a useless twin kept riding the belt (the full-holder reflex re-sent it each lap).
        // "Dig" was only allowed with an EMPTY belt, so the bot waited for 80 s. No cube cleared for ~1.5 laps = stalled.
        // v1.68: the cube count flickers (log 123719: 713–733 on the same board — jellies riding the belt cover
        // cubes). With "any lower reading = progress" every dip restarted the clock and the stall never fired.
        // Use the median of the last 15 readings (~2–3 s) and count only a drop of 3+ cubes as progress.
        progWin.addLast(b.total); while (progWin.size > 15) progWin.removeFirst()
        val med = progWin.sorted()[progWin.size / 2]
        if (progTotal < 0 || med < progTotal - 2 || med > progTotal + 60) { progTotal = med; progAt = now }
        val stalledMs = now - progAt
        val stalled = stalledMs > maxOf(12_000L, lapEstimate * 3 / 2)
        stalledNow = stalled; stalledFor = stalledMs
        if (a.beltCount > 0 && stalledMs > 6000) log.append("progress watch: board ~$med (best $progTotal), nothing cleared for ${stalledMs / 1000}s${if (stalled) " -> STALLED" else ""}\n")
        // did the previous tap do anything? (a 連體 group whose members are not all at the front ignores taps)
        val sig = stateSig(a)
        val fsig = frontSig(a)
        val lk = lastTapKey
        if (lk != null) {
            if (now - lastTapAt < 450) { log.append("checking tap effect…\n"); return null }
            // the jelly behind can look exactly the same (same colour, same number): then the belt counter going up
            // or the second row shifting tells us the tap worked
            val beltUp = a.beltFromCounter && a.beltCount > lastTapBelt && lastReflexAt < lastTapAt
            val d2Now: Rgb? = if (lastTapX >= 0) a.deck2.firstOrNull { abs(it.x - lastTapX) < 60 }?.color else null
            val d2Then = lastTapD2
            val d2Changed = lastTapX >= 0 && d2Then != null && (d2Now == null || d2Now.dist(d2Then) > 60)
            val gone = beltUp || when {
                // v1.80: a reflex re-send after our tap closes the holder up: then look for the tapped jelly in any slot
                lastTapHolder >= 0 -> if (lastReflexAt > lastTapAt) a.holder.none { it != null && sameAsTapped(it) }
                    else a.holder[lastTapHolder]?.let { sameAsTapped(it) } != true
                // revive row: the row closes up to the left when one leaves, so that slot then shows another jelly
                lastTapRevive >= 0 -> a.revive.firstOrNull { it.index == lastTapRevive }?.let { sameAsTapped(it) } != true
                lastTapX >= 0 -> a.deck.firstOrNull { abs(it.x - lastTapX) < 60 }?.let { sameAsTapped(it) } != true || d2Changed
                else -> sig != lastStateSig
            }
            if (!gone) {
                if (launches.isNotEmpty()) launches.removeAt(launches.size - 1)
                if (lastTapCancelled) log.append("previous tap was cancelled by the system and had no effect ($lk) -> NOT banned, may retry\n")
                else {
                    banned[lk] = (if (lk.startsWith("D")) deckSig(a) else fsig) to (now + 30000)
                    banSeats[lk] = freeSeats(a)
                    if (freeSeats(a) >= 0) tetherNeed[lk] = minOf(3, maxOf(tetherNeed[lk] ?: 0, freeSeats(a) + 1))
                    log.append("previous tap had no effect ($lk, ${freeSeats(a)} seats free) -> TETHERED: skip until the jellies around it change${if ((seatRetry[lk] ?: 0) < 1) " or more seats are free" else ""}\n")
                }
            } else {
                advancedColumns += lastCols
                effAt = now; effBefore = lastTapBelt; effSize = launches.lastOrNull()?.size ?: 1
            }
            lastTapCancelled = false
            lastTapKey = null
        }
        // v1.72: a dead DECK tap stays banned until the deck front row changes (holder traffic used to lift the ban:
        // log 135414, D00 tapped 4 times with H1 launches in between); a dead holder tap until anything changes
        val dsig = deckSig(a)
        // v1.75 (user 11/30: "rope: think of another way"): ropes are not trusted to be seen (cloth covers them, the
        // revive row, triplets). A tap that does nothing marks that jelly TETHERED. It is tried again when the jellies
        // around it change, or ONCE when more seats are free than at the failed tap (a hidden partner needs a seat
        // too); if that also fails, only a change around it lifts the ban.
        val freeNow = freeSeats(a)
        banned.entries.removeAll { e ->
            val k = e.key
            val struct = e.value.first != (if (k.startsWith("D")) dsig else fsig)
            val seats = freeNow >= 0 && (banSeats[k] ?: 99) < freeNow && (seatRetry[k] ?: 0) < 1 && freeNow >= (tetherNeed[k] ?: 0)
            if (seats) { seatRetry[k] = (seatRetry[k] ?: 0) + 1; log.append("tethered $k: ${freeNow} seats free now (was ${banSeats[k]}) -> one more try\n") }
            if (struct) seatRetry.remove(k)
            e.value.second < now || struct || seats
        }
        // re-derive in-flight cluster numbers from their stored colours (cluster ids change between frames)
        run {
            val an = Analyzer()
            for (l in launches) if (l.colors.isNotEmpty()) l.clusters = l.colors.map { an.matchCluster(it, b.clusters, 190f) }.toIntArray()
        }
        // ---- holder arrivals: jellies that arrive in the holder release the oldest reservations
        val holderNow = a.holder.count { it != null }
        for (i in 0 until 5) {
            val h = a.holder[i]; val sg = h?.let { "${it.color}" }
            if (sg != null && holderSigPrev[i] == null) holderSince[i] = now
            holderSigPrev[i] = sg
        }
        // newly arrived holder jellies, matched to reserved launches by colour (a group may fly in one per frame)
        for (i in 0 until 5) {
            val h = a.holder[i]
            if (h != null && holderSince[i] == now && holderPrev >= 0) arrivedPool += h.cluster
        }
        run {
            val it = launches.iterator()
            while (it.hasNext()) {
                val l = it.next()
                if (!l.reserved) continue
                val pool = arrivedPool.toMutableList()
                if (l.clusters.all { c -> pool.remove(c) }) {
                    arrivedPool.clear(); arrivedPool.addAll(pool)
                    // came back with exactly its launch ammo: it hit nothing although we predicted hits -> model is wrong here
                    val back = a.holder.filterNotNull().filter { h -> h.cluster in l.clusters }.sumOf { it.ammo ?: -1000 }
                    if (l.ammo != null && back == l.ammo.sum() && (l.predHits ?: 0) > 0) {
                        noHit += l.colors.map { "${it.r / 12},${it.g / 12},${it.b / 12}" } .joinToString("+") to b.total
                        log.append("!! model mismatch: ${l} predicted ${l.predHits} hits but hit nothing -> not relaunching it until cubes get cleared; re-measuring the grid\n")
                        gridSuspect = true
                        suspectCells += l.predCells
                    }
                    // its number can't be read in the holder? use what the simulation says is left
                    val lf = l.left
                    if (lf != null) for (i in 0 until 5) {
                        val h = a.holder[i] ?: continue
                        val k = l.clusters.indexOf(h.cluster)
                        if (h.ammo == null && holderSince[i] == now && k >= 0 && lf[k] > 0) {
                            h.ammo = lf[k]; holderHint[i] = lf[k]; log.append("holder ${h.key}: number unreadable, predicted ${lf[k]} left\n")
                        }
                    }
                    returnSamples += now - l.t; if (returnSamples.size > 10) returnSamples.removeAt(0)
                    // v2.12 (user rule 3: members of a group land one by one; learn the gap, start small): the arrival
                    // times of this group's members in the holder
                    if (l.size > 1) {
                        val ts = (0 until 5).filter { i -> a.holder[i]?.let { h -> h.cluster in l.clusters } == true && now - holderSince[i] < 3000 }
                            .map { holderSince[it] }.sorted()
                        if (ts.size >= 2) {
                            val gap = (ts.last() - ts.first()) / (ts.size - 1)
                            if (gap in 20..1500) {
                                val old = returnGapMs
                                returnGapMs = ((returnGapMs * 3 + gap) / 4).coerceIn(60L, 1000L)
                                log.append("group landing gap measured ${gap}ms -> returnGapMs $old -> $returnGapMs\n")
                            }
                        }
                    }
                    // v2.12 shadow scoreboard: how many cubes did it really hit, and which model said so
                    val la = l.ammo; val ph = l.predHits; val th = l.tsimHits
                    if (la != null && back >= 0 && ph != null && th != null) {
                        val actual = la.sum() - back
                        // v2.13 (log 105948: "actual hits −17", returns after 0.4 s): a return that comes back too early or
                        // with more ammo than it left with was matched to the wrong launch -> not scored
                        if (actual < 0 || now - l.t < lapEstimate * 6 / 10) log.append("TSIM check skipped: $l back ${(now - l.t) / 100 / 10.0}s, ammo $back of ${la.sum()} (matched to the wrong launch?)\n")
                        else {
                            tsimN++; lapErr += kotlin.math.abs(ph - actual); tsimErr += kotlin.math.abs(th - actual)
                            log.append("TSIM check: $l actual hits $actual, lap model $ph, timed $th — mean error so far lap %.1f / timed %.1f (n=$tsimN)\n".format(lapErr.toFloat() / tsimN, tsimErr.toFloat() / tsimN))
                            // v2.32: expected vs actual, one greppable line per returned launch
                            val ok = kotlin.math.abs(ph - actual) <= maxOf(2, actual / 5)
                            log.append("OUTCOME launch ${l.colors.joinToString("+") { Palette.jelly(it) ?: it.toString() }} ammo=${la.sum()} predicted=$ph timed=$th actual=$actual back=$back ${if (ok) "ok" else "MISS"}\n")
                        }
                    }
                    log.append("returned: $l\n"); it.remove()
                }
            }
            // arrivals of a "sure-empty" launch (it should have vanished) — check them even while other (reserved)
            // jellies are on the belt: it came back, and if with all its shots, the model is wrong for that colour
            run {
                val sureBack = launches.filter { l -> !l.reserved && now - l.t > lapEstimate * 0.6 && l.clusters.any { c -> c in arrivedPool } }
                for (l in sureBack) {
                    val back = a.holder.filterNotNull().filter { h -> h.cluster in l.clusters && holderSince[h.index] == now }.sumOf { it.ammo ?: -1000 }
                    if (l.ammo != null && back == l.ammo.sum() && (l.predHits ?: 0) > 0) {
                        noHit += l.colors.map { "${it.r / 12},${it.g / 12},${it.b / 12}" }.joinToString("+") to b.total
                        log.append("!! model mismatch: $l predicted ${l.predHits} hits (sure-empty) but came back untouched -> not relaunching it until cubes get cleared\n")
                        gridSuspect = true
                        suspectCells += l.predCells
                    } else log.append("!! $l was predicted to empty but came back (ammo now $back)\n")
                    for (c in l.clusters) arrivedPool.remove(c)
                    launches.remove(l)
                }
            }
            // arrivals nobody reserved for: a prediction was wrong
            val stale = arrivedPool.size - launches.filter { it.reserved }.sumOf { it.size }
            if (arrivedPool.isNotEmpty() && launches.none { it.reserved }) {
                log.append("!! ${arrivedPool.size} jelly(s) came back that were predicted to empty: $arrivedPool\n")
                // a "sure-empty" launch came back: if it came back with all its shots, it hit nothing -> the model is
                // wrong for that colour; don't send it again until cubes really get cleared, and re-measure the grid
                for (l in launches.filter { !it.reserved && it.clusters.any { c -> c in arrivedPool } }) {
                    val back = a.holder.filterNotNull().filter { h -> h.cluster in l.clusters && holderSince[h.index] == now }.sumOf { it.ammo ?: -1000 }
                    if (l.ammo != null && back == l.ammo.sum() && (l.predHits ?: 0) > 0) {
                        noHit += l.colors.map { "${it.r / 12},${it.g / 12},${it.b / 12}" }.joinToString("+") to b.total
                        log.append("!! model mismatch: $l predicted ${l.predHits} hits (sure-empty) but hit nothing -> not relaunching it until cubes get cleared\n")
                        gridSuspect = true
                        suspectCells += l.predCells
                    }
                    launches.remove(l)
                }
                arrivedPool.clear()
            } else if (stale > 0) arrivedPool.clear()
        }
        holderPrev = holderNow
        // ropes between holder jellies that arrived at different times are false (a group returns together)
        val hl = a.holder.filterNotNull()
        // v1.80 (log 161817, L34): the times are per JELLY now, not per slot. The holder closes up to the left when one
        // leaves; slot times stayed with the slot, so a real triplet (yellow 40 + purple 0 + green 10) that moved from
        // slots 1-3 to 0-2 looked like "arrived 20 s apart", its ropes were dropped, and H0 was tapped 13 times with
        // 1 seat free (each tap only tugged the rope).
        trackArrivals(a, now)
        for (x in hl) x.links.removeAll { o -> o.inHolder && kotlin.math.abs(jellyArr[x.index] - jellyArr[o.index]) > 3000 }
        // belt empty (counter n/n) and nothing launched in the last 1.5 s: nothing can come back any more
        if (a.beltFromCounter && a.beltCount == 0) launches.removeAll { now - it.t > 1500 }
        // expire: launches older than ~one lap have either emptied or come back
        launches.removeAll { now - it.t > lapEstimate * (if (it.reserved) 2 else 1) }
        // truth from the n/5 counter: jellies that may still come back are on the belt, so there can't be more
        // reservations than jellies riding it (re-sent jellies whose return we never saw would pile up otherwise)
        if (a.beltFromCounter) {
            while (launches.filter { it.reserved }.sumOf { it.size } > a.beltCount) {
                val old = launches.filter { it.reserved }.minByOrNull { it.t } ?: break
                launches.remove(old); log.append("reservation $old dropped (only ${a.beltCount} on the belt)\n")
            }
        }
        val inflight = launches.sumOf { it.size }
        val unknownOnBelt = if (a.beltFromCounter) (a.beltCount - inflight).coerceAtLeast(0) else 0
        val reservedSlots = launches.filter { it.reserved }.sumOf { it.size } + unknownOnBelt
        // v2.05 (log 083857, L59 08:37:15): pink 8 went out with 1 free seat, the next frame still showed "1/5" and grey 10
        // was tapped into a full belt -> Out of Space. A tap that just worked holds its seats until the counter moves.
        val lagSeats = if (a.beltFromCounter && now - effAt < 1500 && a.beltCount <= effBefore) effSize else 0
        if (lagSeats > 0) log.append("counter ${a.beltCount}/${a.beltCap} not updated yet after the last launch: counting +$lagSeats seat(s)\n")
        val belt = if (a.beltFromCounter) maxOf(a.beltCount + lagSeats, launches.filter { now - it.t < 1500 }.sumOf { it.size }) else inflight
        log.append("belt=$belt/${a.beltCap} holder=$holderNow reserved=$reservedSlots (unknownOnBelt=$unknownOnBelt) inflight=$launches lapEst=${lapEstimate}ms\n")
        beltCapNow = a.beltCap
        if (belt >= a.beltCap) {
            // v2.28 (log 213204, 21:22:30–21:24:07): stalled 97 s, the belt full in 161 frames, decide() ran twice; the seat
            // reservation is only set INSIDE a search, which never ran -> SPAM refilled every freed seat (70x). While stalled
            // with a deck to dig, keep the reservation alive from here so a seat comes free and the search can run.
            if (stalledNow && stalledFor >= 20_000 && a.deck.isNotEmpty()) {
                if (now - stallPullAt > 10_000) log.append("STALL: belt full for the planner while stalled ${stalledFor / 1000}s -> reserving a seat so the deck can be dug\n")
                stallPullAt = now
            }
            log.append("belt full\n"); return null
        }

        board = b; nCl = b.clusters.size
        // planning board: in-flight jellies with known ammo applied (conservative for same colour)
        val grid0 = b.cells.copyOf()
        val gridPre = b.cells.copyOf()
        val inflightHolder = ArrayList<Grp>()
        for (l in launches) {
            // v1.99 (review): the board already shows what this jelly hit so far: simulate only the rest of its lap, with the
            // shots it should still have there (launch ammo minus the predicted share of hits already made)
            if (l.ammo != null) {
                val frac = ((now - l.t).toFloat() / lapEstimate).coerceIn(0f, 1f)
                val from = (frac * Sim.laneCount(b)).toInt()
                val rem = IntArray(l.ammo.size) { k -> val lf = l.left?.getOrNull(k) ?: 0; val used = (l.ammo[k] - lf).coerceAtLeast(0)
                    (lf + kotlin.math.ceil(used * (1 - frac)).toInt()).coerceAtMost(l.ammo[k]) }
                if (frac < 1f) Sim.lapFrom(b, l.clusters, rem, gridPre, from)
            }
            if (l.reserved) inflightHolder += Grp(l.clusters.indices.map { PJ(l.clusters[it], l.left?.getOrNull(it) ?: 10) }, false)
        }
        repeat(unknownOnBelt) { inflightHolder += Grp(listOf(PJ(-1, 0)), false) }

        // ammo estimate for unreadable numbers: remaining cubes of that colour / jellies of that colour
        val allJ = a.holder.filterNotNull() + a.deck + a.deck2 + a.revive
        fun est(j: Jelly): Int = j.ammo ?: run {
            if (j.cluster < 0) return 10
            val knownAmmo = allJ.filter { it.cluster == j.cluster && it.ammo != null }.sumOf { it.ammo!! }
            val unk = allJ.count { it.cluster == j.cluster && it.ammo == null }.coerceAtLeast(1)
            ((b.counts[j.cluster] - knownAmmo) / unk).coerceIn(5, 50)
        }

        // ---- holder groups (connected by ropes). v1.75: jellies in the revive row are tappable like holder jellies
        // (they go onto the belt and take a seat) but take no holder slot while they wait; a twin split between the
        // holder and the revive row is one group (user 11/30: they leave together)
        val hj = a.holder.filterNotNull() + a.revive.filter { !it.firework }
        val hGroups = components(hj)
        val rootHolder = ArrayList<Grp>()
        val holderTap = ArrayList<Jelly>()
        for (g in hGroups) { rootHolder += Grp(g.map { PJ(it.cluster, est(it)) }, true, g.count { it.revive }); holderTap += g.firstOrNull { it.inHolder } ?: g[0] }
        if (a.revive.isNotEmpty()) log.append("revive row: ${a.revive.joinToString(" ") { "${it.key}:${it.cluster}/${it.ammo ?: "?"}${if (it.links.isNotEmpty()) "⛓" + it.links.joinToString(",") { l -> l.key } else ""}" }}\n")
        val nRootHolderReady = rootHolder.size
        val blocked = HashSet<Int>()
        rootHolder += inflightHolder

        // ---- deck columns: front + second row + remembered future
        val fronts = a.deck.sortedBy { it.x }
        val ents = ArrayList<PJ>(); val eCol = ArrayList<Int>(); val eJelly = ArrayList<Jelly?>()
        val cols = ArrayList<MutableList<Int>>()
        val idOf = HashMap<Jelly, Int>()
        val futureIds = HashMap<Pair<Int, Int>, Int>()
        val unknownAmmo = HashSet<Int>()
        val hiddenIds = HashSet<Int>()
        val futScissors = HashMap<Int, Rgb>()
        val futUnverified = ArrayList<Int>()            // v2.32: remembered entries whose colour was never confirmed
        val chainBelow = HashMap<Int, Int>()            // phantom chain member -> the second-row jelly it hangs from
        for ((ci, f) in fronts.withIndex()) {
            val list = ArrayList<Int>()
            fun addE(p: PJ, j: Jelly?) { ents += p; eCol += ci; eJelly += j; list += ents.size - 1; if (j != null) idOf[j] = ents.size - 1 }
            addE(PJ(f.cluster, est(f)), f)
            val r2 = a.deck2.firstOrNull { abs(it.x - f.x) < 60 }
            if (r2 != null) {
                addE(PJ(r2.cluster, est(r2)), r2)
                // v1.91: a same-column chain continues below the second row: one more member we can't see (unknown colour,
                // takes a seat and may come back) unless the level memory already knows that row
                if (r2.deeperChain && future[ci].isNullOrEmpty()) { addE(PJ(UNKNOWN_CL, 10), null); chainBelow[list.last()] = list[list.size - 2] }
                future[ci]?.forEachIndexed { k, fj ->
                    // -1 ammo = ice / cloth (unknown jelly inside), -2 = firework (no colour, no ammo)
                    val cl = if (fj.ammo != null && fj.ammo < 0) -1 else Analyzer().matchCluster(fj.color, b.clusters)
                    addE(PJ(cl, if (fj.ammo == -2 || fj.ammo == -4) 0 else fj.ammo ?: 10), null); futureIds[ci to k + 2] = ents.size - 1
                    if (fj.ammo == -4) futScissors[ents.size - 1] = fj.color
                    if (fj.ammo == null) unknownAmmo += ents.size - 1
                    if (!fj.verified && cl >= 0) futUnverified += ents.size - 1
                }
            }
            cols += list
        }
        // union-find over deck entries
        val parent = IntArray(ents.size) { it }
        val gSize = IntArray(ents.size) { 1 }
        fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
        fun union(x: Int, y: Int) { val a = find(x); val b = find(y); if (a != b) { parent[a] = b; gSize[b] += gSize[a] } }
        for ((j, id) in idOf) for (o in j.links) idOf[o]?.let { union(id, it) }
        for ((ph, r2id) in chainBelow) union(ph, r2id)
        // remembered row below a deeperChain second-row jelly: same chain
        for ((j, id) in idOf) if (j.deeperChain) futureIds[cols.indexOfFirst { id in it } to 2]?.let { union(id, it) }
        for ((ci, list) in future) list.forEachIndexed { k, fj ->
            val me = futureIds[ci to k + 2] ?: return@forEachIndexed
            for ((oc, orow) in fj.links) {
                // v2.00 (log 064931, L56): a remembered deep rope resolved onto the visible front D00 (purple 40, no rope on
                // screen) and chained it with 8 deep jellies of columns 1 and 2 -> a 9-jelly "group" that can never leave:
                // D00 was never a candidate, 3 restarts in a row ended in the same dead end. A remembered rope into a visible
                // row only counts when that jelly shows a rope going deeper; a partner already launched (row < 0) is stale.
                if (orow < 0) { log.append("rope (remembered) c$ci r${k + 2} -> c$oc r$orow: partner already gone, ignored\n"); continue }
                if (orow < 2) {
                    val vis = cols.getOrNull(oc)?.getOrNull(orow)
                    val vj = vis?.let { eJelly[it] }
                    // v2.05b (log 085009, L59): D00 purple 40's rope runs behind the cloth to c1 r2, but vision attached it to D10
                    // (the jelly behind) -> no "deeper" flag -> the right remembered rope was dropped and D00 was tapped with 4
                    // free seats. Any rope seen on that jelly (or on its column partner) is enough evidence; only a jelly
                    // with no rope at all on screen (L56 D00) rejects the memory.
                    val anyRope = vj != null && (vj.hiddenLink || vj.deeperChain || vj.links.isNotEmpty() ||
                        a.deck2.any { it.links.any { l -> l === vj } || (abs(it.x - vj.x) < 60 && (it.links.isNotEmpty() || it.hiddenLink)) })
                    if (vis == null || vj == null || !anyRope) {
                        log.append("rope (remembered) c$ci r${k + 2} -> ${vj?.key ?: "c$oc r$orow"} ignored: no rope on that jelly on screen\n"); continue
                    }
                }
                val other = if (orow < 2) cols.getOrNull(oc)?.getOrNull(orow) else futureIds[oc to orow]
                if (other == null) { hiddenIds += me; continue }      // partner deeper than we know: blocked
                // the game has twins and triplets only: a remembered rope that would make a bigger group is wrong
                if (find(me) != find(other) && gSize[find(me)] + gSize[find(other)] > 3) {
                    log.append("rope (remembered) c$ci r${k + 2} -> c$oc r$orow ignored: the group would have ${gSize[find(me)] + gSize[find(other)]} jellies\n"); continue
                }
                union(me, other)
            }
        }
        // a visible deck jelly whose rope leads to a jelly we cannot see -> its group can never be complete
        val gMap = LinkedHashMap<Int, MutableList<Int>>()
        for (i in ents.indices) gMap.getOrPut(find(i)) { ArrayList() } += i
        groups = gMap.values.toList()
        entIce = IntArray(ents.size) { i -> eJelly[i]?.ice ?: -1 }
        // v1.83 (log 172322, L35): a rope SEEN going behind the second row is only a hint. The rope really belonged to
        // D02 (black 4, tied to a yellow deep in column 1), but was read as D01's -> the free twin D00+D01 was blocked,
        // D02 was TETHERED, and the bot stopped with "STUCK" although D00+D01 was the move. When nothing else is
        // possible, the visual hint is doubted once per deck front: the blocked group is tried like any rope (a dead
        // tap marks it TETHERED, then STUCK is real). Ropes known from the level memory's deeper rows stay blocked.
        // (also for a few seconds after arming: a flickering number read must not change the deck signature away)
        val doubtHidden = hiddenDoubtSig == dsig || (hiddenDoubtSig != null && now - hiddenDoubtAt < 4000)
        entHidden = BooleanArray(ents.size) { i -> (eJelly[i]?.hiddenLink == true && !doubtHidden) || i in hiddenIds }
        hiddenHintNow = eJelly.filterNotNull().filter { it.hiddenLink }.map { it.key }
        if (doubtHidden && hiddenHintNow.isNotEmpty()) log.append("hidden rope hint on ${hiddenHintNow.joinToString(",")} doubted (try once)\n")
        // v1.89 scissors -> the net of their colour (cut when they reach the front; they leave by themselves)
        entNet = IntArray(ents.size) { i ->
            val col = eJelly[i]?.takeIf { it.scissors }?.let { it.scColor ?: it.color } ?: futScissors[i]
            if (col == null || b.nets.isEmpty()) -1
            else b.nets.indices.minByOrNull { Rgb.hueDiff(b.nets[it].hue, col.hue) }?.takeIf { Rgb.hueDiff(b.nets[it].hue, col.hue) < 35f } ?: -1
        }
        if (b.nets.isNotEmpty()) log.append("nets: ${b.nets.indices.joinToString { j -> "$j ${b.nets[j]} ${b.netOf.count { it == j && true }} cells" }}; scissors ${entNet.indices.filter { entNet[it] >= 0 }.joinToString { "c${eCol[it]}r${cols[eCol[it]].indexOf(it)}->net${entNet[it]}" }.ifEmpty { "none known" }}\n")
        entPJ = ents; entCol = eCol.toIntArray(); colEnts = cols; entGroup = IntArray(ents.size).also { arr -> groups.forEachIndexed { gi, g -> g.forEach { arr[it] = gi } } }

        val rootSlots = slots(rootHolder)
        log.append("holderGroups=${hGroups.map { g -> g.joinToString("+") { "${it.cluster}:${est(it)}" } }} inflightReturns=${inflightHolder.size} slotsUsed=$rootSlots\n")
        log.append("deck groups: " + groups.joinToString(" ") { g -> g.joinToString("+") { e -> "c${entCol[e]}:${ents[e].cl}/${ents[e].ammo}" } } + "\n")

        fun moveJellies(mv: Move): List<Jelly> =
            if (mv.holderIdx >= 0) hGroups[mv.holderIdx] else groups[mv.deckGroup].mapNotNull { eJelly[it] }
        fun mvSize(mv: Move) = if (mv.holderIdx >= 0) hGroups[mv.holderIdx].size else groups[mv.deckGroup].size
        // v1.76: the search also looks at moves that only lack belt seats right now (see SEAT WAIT); they are never
        // played before their seats are free
        val rootOk = { mv: Move ->
            if (mv.holderIdx >= nRootHolderReady) false
            else {
                val js = moveJellies(mv)
                val size = mvSize(mv)
                js.size == size && js.none { it.cloth || it.firework } && js.none { tapKey(it) in banned } && js.none { it.cluster in blocked } && size <= a.beltCap
            }
        }
        fun seatOk(mv: Move) = belt + maxOf(mvSize(mv), moveJellies(mv).maxOfOrNull { tetherNeed[tapKey(it)] ?: 0 } ?: 0) <= a.beltCap

        // v1.76: "unlock" value of a move: how much the holder (and the returning jellies) could hit after it, minus
        // before it, and how many holder units stop being dead weight. Opening a frame (purple around pink) is worth
        // far more than its own hits.
        fun holderPot(grid: IntArray, skip: Int): Pair<Int, Int> {
            val exp = Sim.exposed(b, grid, nCl); var pot = 0; var dead = 0
            for ((gi, g) in rootHolder.withIndex()) {
                if (gi == skip) continue
                val p = g.m.sumOf { if (it.cl in 0 until nCl && it.ammo > 0) min(it.ammo, exp[it.cl]) else 0 }
                pot += p; if (p == 0 && g.m.any { it.cl >= 0 }) dead += g.m.size - g.free
            }
            return pot to dead
        }
        val potBase = holderPot(gridPre, -1)
        fun unlockOf(mv: Move): Pair<Int, Int> {
            val mem = if (mv.holderIdx >= 0) rootHolder[mv.holderIdx].m else groups[mv.deckGroup].map { ents[it] }
            if (mem.any { it.cl < 0 }) return 0 to 0
            val g = gridPre.copyOf(); Sim.lap(b, mem.map { it.cl }.toIntArray(), mem.map { it.ammo }.toIntArray(), g)
            val skip = if (mv.holderIdx >= 0) mv.holderIdx else -1
            val before = if (skip >= 0) holderPot(gridPre, skip) else potBase
            val after = holderPot(g, skip)
            return (after.first - before.first) to (before.second - after.second)
        }

        // ---- beam search
        // v1.89: scissors already at the front are on their way: their net counts as cut
        val ptr0 = IntArray(cols.size); val gridRoot = gridPre.copyOf()
        if (entNet.any { it >= 0 }) cutNets(gridRoot, ptr0, cols.indices.toList())
        val root = Node(gridRoot, rootHolder, ptr0, 0, false, null, 0, iceLeft = IntArray(ents.size) { i -> maxOf(0, entIce[i]) })
        val rootMoves = moves(root, true, rootOk)

        // ---- full-level solver (see notes at solve()): is every colour's ammo enough for its cubes?
        val cubesBy = IntArray(nCl); for (v in gridPre) if (v >= 0 && v < nCl) cubesBy[v]++
        val ammoBy = IntArray(nCl)
        for (g in rootHolder) for (m in g.m) if (m.cl in 0 until nCl) ammoBy[m.cl] += m.ammo
        for (e in ents) if (e.cl in 0 until nCl) ammoBy[e.cl] += e.ammo
        // v2.32 COLOUR REPAIR (log 20261207, L18 tries 2–14: "COLOUR CHECK" 345 times, orange up to 520 ammo for 290 cubes;
        // remembered rows written at the wrong depth by a drifted deck pointer, and colours repainted by Claw reads taken mid-animation;
        // both fixed in LevelMemory.absorbClaw, this stays as the safety net). A colour can't carry more ammo than its
        // cubes (the game's own conservation rule, see "ammo inferred" below). Remembered jellies of an over-full colour
        // whose colour was never confirmed on screen are not counted on: they become 'unknown colour' (they take a seat,
        // hit nothing in the model, may come back) until the deck brings them to the screen.
        run {
            val over = (0 until nCl).filter { ammoBy[it] > cubesBy[it] + maxOf(20, cubesBy[it] / 5) }
            if (over.isEmpty() || futUnverified.isEmpty()) return@run
            val note = ArrayList<String>()
            for (c in over) {
                val before = ammoBy[c]; var n = 0
                // the deepest (read last, from the least reliable views) first
                for (i in futUnverified.filter { ents[it].cl == c }.sortedByDescending { it }) {
                    if (ammoBy[c] <= cubesBy[c]) break
                    ammoBy[c] -= ents[i].ammo; ents[i] = PJ(UNKNOWN_CL, ents[i].ammo); n++
                }
                if (n > 0) note += "$c (${b.clusters.getOrNull(c)} ${Palette.cube(b.clusters[c]) ?: "?"}) $before->${ammoBy[c]}/${cubesBy[c]}: $n unconfirmed"
                stats.repaired += n
            }
            if (note.isNotEmpty()) log.append("COLOUR REPAIR: remembered jellies of over-full colours set to 'unknown colour' — ${note.joinToString("; ")}\n")
        }
        // conservation trick: a level's ammo per colour equals its cubes. If exactly one jelly of a colour has an
        // unreadable number, its ammo is whatever is missing.
        for (i in ents.indices) if (eJelly[i]?.let { it.ammo == null } == true) unknownAmmo += i
        if (belt == 0) for (c in 0 until nCl) {
            val unk = unknownAmmo.filter { ents[it].cl == c }
            if (unk.size != 1) continue
            val missing = cubesBy[c] - (ammoBy[c] - ents[unk[0]].ammo)
            val othersComplete = (0 until nCl).all { k -> k == c || ammoBy[k] >= cubesBy[k] }
            if (missing in 1..60 && othersComplete) {
                log.append("ammo inferred: colour $c unknown jelly = $missing (cubes ${cubesBy[c]} − known ${ammoBy[c] - ents[unk[0]].ammo})\n")
                ammoBy[c] += missing - ents[unk[0]].ammo
                ents[unk[0]] = PJ(c, missing)
            }
        }
        val complete = (0 until nCl).all { ammoBy[it] >= cubesBy[it] }
        // v1.59 colour check: a level carries about as much ammo per colour as it has cubes. Far MORE ammo than
        // cubes for one colour means jellies were matched to the wrong cubes (v1.57: sky 50/250 vs cyan 60/30).
        val overfull = (0 until nCl).filter { ammoBy[it] > cubesBy[it] + maxOf(20, cubesBy[it] / 5) }
        if (overfull.isNotEmpty()) log.append("COLOUR CHECK: more ammo than cubes for " +
            overfull.joinToString { "$it (${b.clusters.getOrNull(it)} ${Palette.cube(b.clusters[it]) ?: "?"}): ${ammoBy[it]}/${cubesBy[it]}" } +
            " – a jelly colour may be matched wrong\n")
        log.append("ammo vs cubes per colour: " + (0 until nCl).joinToString(" ") { "$it:${ammoBy[it]}/${cubesBy[it]}" } + if (complete) "  (deck fully known)\n" else "\n")
        // only worth the time when its plan will be followed (whole deck known, or this level was already lost once)
        val sol = if (useSolver && (complete || lostBefore)) solve(root, solveMs, complete, log) else null
        lastSolved = sol?.found == true && complete
        if (sol != null) { stats.solver = sol.why; stats.solverSims = sol.nodes; stats.solverMs = sol.ms }
        val tb = thinkHarder; if (sol != null) thinkHarder = false     // the solver already looked far ahead
        val firstBest = java.util.IdentityHashMap<Move, Double>()
        val firstNode = java.util.IdentityHashMap<Move, Node>()
        var beam = listOf(root)
        var best: Node? = null
        var doomedAt = -1
        val tSearch = System.currentTimeMillis()
        val bw0 = beamWidth
        if (thinkHarder) beamWidth = bw0 * 2
        if (fastMs > 0 && !thinkHarder) beamWidth = 60          // belt moving: look a few moves ahead, decide now
        val depthCap = if (thinkHarder) maxDepth + 12 else if (fastMs > 0) 8 else maxDepth
        stats.rootMoves = rootMoves.size
        for (d in 1..depthCap) {
            if (d > 4 && System.currentTimeMillis() - tSearch > (if (fastMs > 0) fastMs else if (thinkHarder) 2500 else 1800)) { log.append("search: time cap at depth $d\n"); stats.timeCapped = true; break }
            stats.depth = d
            val children = ArrayList<Node>()
            var terminals = 0
            for (n in beam) {
                val ms = if (n === root) rootMoves else moves(n, false, rootOk)
                if (ms.isEmpty() && n !== root) { terminals++; if (best == null || n.score > best!!.score) best = n; continue }
                for (mv in ms) {
                    val c = apply(n, mv) ?: continue; c.score = eval(c); children += c
                    val f = c.first!!; if (c.score > (firstBest[f] ?: Double.NEGATIVE_INFINITY)) { firstBest[f] = c.score; firstNode[f] = c }
                }
            }
            stats.nodes += children.size
            if (children.isEmpty()) break
            val ok = children.filter { !it.fail }
            if (ok.isEmpty() && terminals == 0 && (best == null || best!!.fail)) { doomedAt = d; if (best == null) best = children.maxBy { it.score }; break }
            // diversity: every first move keeps its own share of the beam, so a slower opening that pays
            // off later is not crowded out by an opening that clears more cubes immediately
            val pool = (if (ok.isNotEmpty()) ok else children).sortedByDescending { it.score }
            val byFirst = pool.groupBy { System.identityHashCode(it.first) }
            val share = maxOf(8, beamWidth / maxOf(1, byFirst.size))
            val kept = LinkedHashSet<Node>()
            for ((_, ns) in byFirst) kept.addAll(ns.take(share))
            for (n in pool) { if (kept.size >= beamWidth + share) break; kept += n }
            stats.pruned += children.size - kept.size
            beam = kept.toList()
            for (n in beam) if (best == null || n.score > best!!.score) best = n
        }
        beamWidth = bw0; thinkHarder = tb
        stats.ms = System.currentTimeMillis() - tSearch
        lastBestScore = best?.score ?: -1e9
        lastDoomed = doomedAt in 1..4
        doomedStreak = if (lastDoomed && belt == 0) doomedStreak + 1 else 0
        log.append("search: rootMoves=${rootMoves.size} best=${best?.let { "d${it.depth} cleared=${it.cleared} slots=${slots(it.holder)} fail=${it.fail} score=%.0f".format(it.score) }} doomedAt=$doomedAt\n")
        // per first-move summary
        for (mv in rootMoves) {
            val c = apply(root, mv) ?: continue
            log.append("  first ${moveJellies(mv).joinToString("+") { it.key + ":" + est(it) }} -> hits=${c.cleared} fail=${c.fail} eval=%.0f\n".format(eval(c)))
        }

        // trace: the best imagined line for each first move
        fun mvName(m: Move, at: Node): String =
            if (m.holderIdx >= 0) "H[" + at.holder[m.holderIdx].m.joinToString("+") { "${it.cl}:${it.ammo}" } + "]"
            else "D[" + groups[m.deckGroup].joinToString("+") { e -> "c${entCol[e]}:${ents[e].cl}/${ents[e].ammo}" } + "]"
        for (mv in rootMoves) {
            var x = firstNode[mv] ?: continue
            val path = ArrayList<String>()
            while (x.parent != null) { path += "${mvName(x.via!!, x.parent!!)}→${x.hits}(slots ${slots(x.holder)})"; x = x.parent!! }
            log.append("  line ${"%.0f".format(firstBest[mv])}: ${path.reversed().joinToString("  ")}\n")
        }
        // v2.24 (log 172133, L61 try13): stalled 105 s with 8 useless jellies circulating (holder 4 + belt 4, all hitting
        // 0–1), while D02 blue 20 (hits 20) and two dark 40 (hits 13) waited. The reflex/SPAM re-sent every jelly that
        // came back, so the one free seat was never the planner's, and when the planner did run, a holder jelly that
        // "hits 1" ranked level with the deck pulls (same imagined line). Stalled 20 s+: a deck pull that clears 10+
        // right away goes first, and it reserves the free seat (seatWaitSeats >= 1 -> re-sends only on overflow).
        val immediate = rootMoves.associateWith { apply(root, it)?.cleared ?: 0 }
        val stallPulls = if (stalledFor >= 20_000) rootMoves.filter { it.holderIdx < 0 && (immediate[it] ?: 0) >= 10 } else emptyList()
        if (stallPulls.isNotEmpty()) {
            if (now - stallPullAt > 6000) log.append("STALL PULL: stalled ${stalledFor / 1000}s, deck pulls that clear now: ${stallPulls.joinToString { m -> moveJellies(m).joinToString("+") { it.key } + "→" + immediate[m] }} -> they go first, 1 seat reserved\n")
            stallPullAt = now
        }
        // ---- pick the best first move that is SAFE right now
        val ranked = if (stallPulls.isEmpty()) rootMoves.sortedByDescending { firstBest[it] ?: Double.NEGATIVE_INFINITY }
            else rootMoves.sortedWith(compareByDescending<Move> { if (it in stallPulls) immediate[it] ?: 0 else -1 }.thenByDescending { firstBest[it] ?: Double.NEGATIVE_INFINITY })
        val relaxed = ArrayList<Any>()
        val digs = ArrayList<Any>()
        val digsWide = ArrayList<Any>()
        val endAny = ArrayList<Any>()
        val softAll = ArrayList<Any>()      // every candidate that fits (no hard failure), for following the solver
        class Ok(val mv: Move, val js: List<Jelly>, val cls: IntArray, val am: IntArray, val ammoKnown: Boolean, val sure: Boolean, val hits: Int, val size: Int, val score: Double) {
            var unlock = 0; var revived = 0
            val key get() = unlock >= 10 || revived >= 1
        }
        val oks = ArrayList<Ok>()
        val seatBlocked = ArrayList<Ok>()       // v1.76: fine except for belt seats
        val roomBlocked = ArrayList<Ok>()       // v1.77: opens targets but doesn't fit the units budget yet
        for (mv in ranked) {
            val js = moveJellies(mv)
            val mem = if (mv.holderIdx >= 0) rootHolder[mv.holderIdx].m else groups[mv.deckGroup].map { ents[it] }
            val cls = mem.map { it.cl }.toIntArray(); val am = mem.map { it.ammo }.toIntArray()
            val ammoKnown = js.all { it.ammo != null }
            val freed = if (mv.holderIdx >= 0) js.count { it.inHolder } else 0     // revive-row members free no holder slot
            // hits this lap on the current board, and how many cubes it could reach at most
            val hits = am.sum() - Sim.lap(b, cls, am, gridPre.copyOf()).sum()
            // every member that still has ammo must have clearly more reachable cubes of its colour than
            // its ammo plus the ammo of same-coloured jellies already on the belt
            var slack = Int.MAX_VALUE; var reachAlone = 0; var competitors = 0
            var splitShare: Int? = null
            for (i in cls.indices) {
                if (am[i] <= 0) continue
                val r = 999 - Sim.lap(b, intArrayOf(cls[i]), intArrayOf(999), grid0.copyOf())[0]
                val comp = launches.sumOf { l -> l.clusters.indices.sumOf { k -> if (l.clusters[k] == cls[i]) (l.ammo?.getOrNull(k) ?: 50) else 0 } } +
                    cls.indices.filter { it < i && cls[it] == cls[i] }.sumOf { am[it] }
                reachAlone += r; competitors += comp
                slack = minOf(slack, r - am[i] - comp)
                // v2.30: same colour already out with KNOWN ammo, and not enough cubes for both
                val compKnown = launches.sumOf { l -> l.clusters.indices.sumOf { k -> if (l.clusters[k] == cls[i]) (l.ammo?.getOrNull(k) ?: 0) else 0 } }
                if (compKnown > 0 && r < compKnown + am[i]) splitShare = minOf(splitShare ?: Int.MAX_VALUE, maxOf(0, r - compKnown))
            }
            if (slack == Int.MAX_VALUE) slack = 0
            val margin = maxOf(1, (am.max() + 4) / 5)
            val sureEmpty = ammoKnown && slack >= margin && mem.none { it.cl < 0 }
            val need = holderNow - freed + reservedSlots + (if (sureEmpty) 0 else mem.size)
            // v1.79: units this move ADDS to play (a holder relaunch adds only its revive-row members)
            val adds = if (mv.holderIdx >= 0) mem.size - freed else mem.size
            val overBudget = !sureEmpty && adds > 0 && need > capTotal
            val busy = belt > 0
            // unknown jellies on the belt still reserve space, but do not block "one at a time"
            val reservedUnits = launches.count { it.reserved }
            // only a NEW jelly entering the holder can be "low yield"; relaunching a holder group never adds slots
            val efficient = mv.holderIdx >= 0 || hits * 4 >= am.sum() || hits >= am.sum()
            val score = firstBest[mv]
            // endgame: deck empty and all remaining jellies fit in the holder -> no launch can overflow it
            val endgame = isEndgame(a, holderNow + belt)
            val why = if (endgame) (if (hits == 0) "hits nothing" else null) else when {
                score == null || score < -1e6 -> "plan fails"
                hits == 0 && mv.holderIdx >= 0 -> "holder group would hit nothing (pointless lap)"
                // v2.29 (observe log 220442: the user cleared 1690 -> 888, the bot 1760 -> 1267): in 62 of the user's moves the
                // bot wanted to re-send a holder jelly that hits 0-1; the user never did — black 40 / orange 10 / cyan 36 stayed
                // parked in H0-H2 for 70+ moves while H3/H4 and the belt worked. A holder lap that clears 1 of 5+ ammo stays parked.
                hits <= 1 && mv.holderIdx >= 0 && am.sum() >= 5 && !stalled -> "low-yield lap (hits $hits of ${am.sum()}): stays parked"
                // v2.30 (user 12/03: "two of the same colour: pick ONE to clear more, even if neither empties — obvious"):
                // a same-coloured jelly is already on the belt and the reachable cubes can't feed both -> the newcomer only
                // splits them; let the one out there take them (stalled / sure-empty newcomers excepted)
                splitShare != null && !sureEmpty && !stalled -> "same colour already on the belt: only ~$splitShare cubes left for this one, let one jelly take them"
                hits == 0 && (belt > 0 || ranked.size > 1) -> "hits nothing"
                overBudget -> "unsafe: holder $holderNow-$freed + reserved $reservedSlots + ${if (sureEmpty) 0 else mem.size} = $need > $capTotal"
                capTotal <= 5 && !sureEmpty && busy && reservedUnits >= 1 -> "another may-return jelly is still on the belt (one at a time)"
                // a full belt means returning jellies can't be re-sent: the holder alone must absorb a burst
                // v2.27 (log 200433, 20:01:55): this rule rejected D00 red 20 (SURE-EMPTY, the stall pull) -> H0 "hits 1" went
                // instead, then the belt stayed full for 2.5 min and the planner never ran again. A sure-empty stall pull
                // empties its own seat within one lap: allowed (TSIM still gets one veto).
                // v2.28 (log 213204, 21:24:07): allowed with a return 0.9 s away -> holder 5 + full belt -> Out of Space 1 s
                // later. Only when nothing comes back within 2.5 s (the next frames get another chance).
                capTotal > 5 && belt + mem.size >= a.beltCap && holderNow - freed > 3 && !(sureEmpty && stallPulls.any { it === mv } && incoming(a, 2500) == 0) -> "belt would be full while the holder already has ${holderNow - freed}${if (sureEmpty && stallPulls.any { it === mv }) " (stall pull: a jelly comes back within 2.5 s)" else ""}"
                // with belt parking the reflexes keep the holder clear; holding back slots only slows the game down
                capTotal <= 5 && !sureEmpty && busy && need > capTotal - 1 -> "keep a spare slot while the belt is busy"
                capTotal <= 5 && spareSlot && !sureEmpty && need > capTotal - 1 && a.deck.isNotEmpty() -> "keep a spare slot (learned from earlier losses)"
                // with belt parking a jelly that comes back is cheap (it just rides another lap): let the search decide
                capTotal <= 5 && !sureEmpty && !efficient && !(holderNow + reservedSlots <= 1 && ranked.none { m -> m !== mv }) -> "low yield ($hits of ${am.sum()}) for a jelly that comes back"
                else -> null
            }
            val (unl, rev) = if (hits > 0) unlockOf(mv) else 0 to 0
            val unlTxt = if (unl > 0 || rev > 0) " unlock=+$unl${if (rev > 0) "/${rev} dead->live" else ""}" else ""
            // v1.76: only the seats are missing -> a SEAT WAIT candidate, never played now
            if (!seatOk(mv)) {
                val sc = cls.map { c -> if (c in b.clusters.indices) b.clusters[c] else Rgb(0, 0, 0) }.joinToString("+") { "${it.r / 12},${it.g / 12},${it.b / 12}" }
                if (mv.holderIdx >= 0 && sc in noHit) continue
                val hardF = score == null || score < -1e6 || overBudget || (hits == 0 && mv.holderIdx >= 0)
                if (hits > 0) blockedHitMax = maxOf(blockedHitMax, hits)
                log.append("  cand ${js.joinToString("+") { it.key + ":" + (it.ammo ?: "?") }} hits=$hits$unlTxt need=$need score=${score?.let { "%.0f".format(it) }} needs ${mem.size} seats, ${a.beltCap - belt} free${if (hardF) " (and unsafe)" else ""}\n")
                stats.cands += "${js.joinToString("+") { it.key }}/h$hits/s${score?.let { "%.0f".format(it) } ?: "-"}/seats"
                if (!hardF && hits > 0) seatBlocked += Ok(mv, js, cls, am, ammoKnown, sureEmpty, hits, mem.size, score!!).also { it.unlock = unl; it.revived = rev }
                else if (hits > 0 && overBudget && mv.holderIdx < 0 && (unl >= 10 || rev >= 1)) roomBlocked += Ok(mv, js, cls, am, ammoKnown, false, hits, mem.size, score ?: -1e7).also { it.unlock = unl; it.revived = rev }
                continue
            }
            log.append("  cand ${js.joinToString("+") { it.key + ":" + (it.ammo ?: "?") }} hits=$hits$unlTxt reach=$reachAlone competitors=$competitors slack=$slack ${if (sureEmpty) "SURE-EMPTY" else "may-return"} need=$need score=${score?.let { "%.0f".format(it) }} ${why ?: "OK"}\n")
            stats.cands += "${js.joinToString("+") { it.key }}/h$hits/s${score?.let { "%.0f".format(it) } ?: "-"}/${if (why == null) "OK" else why.substringBefore(':').substringBefore('(').trim().take(28)}"
            val sigCol = cls.map { c -> if (c in b.clusters.indices) b.clusters[c] else Rgb(0, 0, 0) }.joinToString("+") { "${it.r / 12},${it.g / 12},${it.b / 12}" }
            noHit.entries.removeAll { b.total <= it.value - 30 }   // only real progress (cubes cleared) lifts the ban; read flicker doesn't
            if (mv.holderIdx >= 0 && sigCol in noHit) { log.append("  cand ${js.joinToString("+") { it.key }}: hit nothing last time on this board -> skip\n"); continue }
            if (endgame) endAny += Ok(mv, js, cls, am, ammoKnown, sureEmpty, hits, mem.size, score ?: 0.0)
            val hardFail = score == null || score < -1e6 || overBudget || (hits == 0 && mv.holderIdx >= 0)
            if (!hardFail) softAll += Ok(mv, js, cls, am, ammoKnown, sureEmpty, hits, mem.size, score!!)
            if (why != null && hits == 0 && mv.holderIdx < 0 && !hardFail && need <= (if (stalled && capTotal > 5) capTotal - 3 else 3)) digs += Ok(mv, js, cls, am, ammoKnown, false, 0, mem.size, score!!)
            // v2.29 (log 220442, 21:56:03): a dig (cyan 40, hits 0) at need 8 of 10 filled the field to 9–10 dead units; the
            // two yellow 20 it uncovered never got a seat (69 s, DEAD END). A dig must leave room for what it uncovers plus
            // one return: need <= capTotal - 3 (= seats + 2 in dig mode).
            // v1.70: the last resort before "STUCK" (which stops the bot): a dig with a fuller holder
            else if (why != null && hits == 0 && mv.holderIdx < 0 && !hardFail && need <= maxOf(3, capTotal - 2) && need <= 4 + (capTotal - 5)) digsWide += Ok(mv, js, cls, am, ammoKnown, false, 0, mem.size, score!!)
            if (hits > 0 && overBudget && (unl >= 10 || rev >= 1) && mv.holderIdx < 0)
                roomBlocked += Ok(mv, js, cls, am, ammoKnown, false, hits, mem.size, score ?: -1e7).also { it.unlock = unl; it.revived = rev }
            if (why != null) { if (!hardFail && hits > 0) relaxed += Ok(mv, js, cls, am, ammoKnown, sureEmpty, hits, mem.size, score!!).also { it.unlock = unl; it.revived = rev }; continue }
            oks += Ok(mv, js, cls, am, ammoKnown, sureEmpty, hits, mem.size, score!!).also { it.unlock = unl; it.revived = rev }
        }
        // a jelly that empties costs no slot: prefer it unless the planner clearly prefers something else
        // under pressure (few free slots) prefer the launch most likely to vanish: uses all its ammo, small leftover
        val freeAfterRes = capTotal - holderNow - reservedSlots
        val pressure = freeAfterRes <= 2
        // ---- follow the solver: free moves first (any order is fine), otherwise exactly the planned pull
        // (only with the whole deck known: with a partial deck the "plan" only sees a few pulls ahead)
        val allOks = oks.toList()            // before any plan restriction (learning needs the real alternatives)
        // after a loss on this level, also follow the solver's deepest line with a partial deck
        // (a different, longer-sighted strategy than the one that lost)
        val follow = sol != null && ((sol.found && (complete || lostBefore)) || (lostBefore && !sol.found && sol.partialFirst >= 0))
        val planG = if (sol == null) -1 else if (sol.found) sol.firstCostly else sol.partialFirst
        var followWait = false
        if (follow) {
            val freeMv = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Move, Boolean>())
            for (mv in rootMoves) { val c = apply(root, mv); if (c != null && isFree(root, c)) freeMv += mv }
            val planOk = oks.filter { it.mv in freeMv || (it.mv.deckGroup >= 0 && it.mv.deckGroup == planG) }
            if (planOk.isNotEmpty()) {
                log.append("  (solver: following the plan — ${planOk.size} move(s) allowed)\n")
                oks.clear(); oks.addAll(planOk)
            } else if (belt > 0 && sol!!.found && !stalled) {
                // v2.02 (log 075347, L56): following a PARTIAL line ("no solution in the model", deepest line only) whose pull
                // didn't fit, the bot waited for the belt forever: parking kept the belt busy, nothing was cleared for 40 s+
                // while D00 white 20 (12 hits, OK) was right there; the user took over and won. Wait only for a full
                // solution, and never while the board is stalled.
                // v1.87 (log 153600, L43 try 2): a key group (pink 20 + indigo 20, unlock +20) only lacked a seat, but this
                // early return skipped the SEAT WAIT check below, so parking never stopped and the belt kept 4 dead
                // jellies -> 1 free seat for ~1 minute. Let the SEAT WAIT check run first; wait for the belt after it.
                if (seatBlocked.any { it.key }) followWait = true
                else {
                    log.append("  (solver: planned move not safe yet — waiting for the belt)\n")
                    return null
                }
            } else {
                // the plan's pull was only vetoed by a soft rule (e.g. "hits nothing" = a deliberate dig, or low yield):
                // the solver has checked the whole line, so take it as long as it fits in the holder
                @Suppress("UNCHECKED_CAST")
                val soft = (softAll as List<Ok>).firstOrNull { it.mv.deckGroup >= 0 && it.mv.deckGroup == planG }
                if (soft != null) { log.append("  (solver: taking the planned pull despite a soft rule)\n"); oks.clear(); oks += soft }
            }
        }
        fun leadOf(o: Ok) = o.js.firstOrNull { it.inHolder || it.row == 0 } ?: o.js.first()
        // v1.76: the search treats launches one after another, so "small holder shots first, the key group later"
        // scores the same as the other order — but on the belt the small shots hold the seats the key group needs.
        // A key move (opens targets for dead holder jellies) whose line is about as good as the best goes first.
        val topScore = (oks.map { it.score } + seatBlocked.map { it.score }).maxOrNull() ?: Double.NEGATIVE_INFINITY
        fun keyBonus(o: Ok) = if (o.key && o.score >= topScore - 60) 200.0 + min(150.0, 3.0 * o.unlock) + 60.0 * o.revived else 0.0
        // v2.25b (log 192825, 19:28:11): STALL PULL put D02 red 20 (clears 20) first in the search, but here the key bonus
        // (D00 "dead->live", +200) still won -> D00 was picked, TSIM vetoed it, and red never went although the belt had a
        // free seat. While a stall pull exists it outranks everything (most cubes first).
        fun rank(o: Ok) = (if (stallPulls.any { it === o.mv }) 5000.0 + 10.0 * (immediate[o.mv] ?: 0) else 0.0) +
            o.score + (if (o.sure) 150.0 else 0.0) + keyBonus(o) +
            (if (pressure) 300.0 * o.hits / maxOf(1, o.am.sum()) - 8.0 * maxOf(0, o.am.sum() - o.hits) else 0.0)
        // ---- v1.76 SEAT WAIT: the best key move only lacks seats -> stop spending seats on anything else
        run {
            seatWaitCooldown.entries.removeAll { it.value < now }
            val bestOkRank = oks.filter { it.key }.maxOfOrNull { rank(it) }
            // seats that can be freed at all: whatever the holder can't absorb has to keep riding (parked)
            val reachable = a.beltCap - maxOf(0, holderNow + reservedSlots - 5)
            val cand = seatBlocked.filter { it.key && it.size <= reachable && it.score >= topScore - 60 && keyOf(leadOf(it)) !in avoid && tapKey(leadOf(it)) !in seatWaitCooldown }
                .maxByOrNull { rank(it) }
            // a key move that fits right now wins anyway (bonus above); wait only if nothing as good is playable
            if (cand != null && (bestOkRank == null || rank(cand) > bestOkRank + 50)) {
                val k = tapKey(leadOf(cand))
                val w = seatWait?.takeIf { it.key == k } ?: SeatWait(k, cand.size, now, cand.js.joinToString("+") { it.key + ":" + (it.ammo ?: "?") }).also {
                    log.append("SEAT WAIT start: ${it.what} (unlock +${cand.unlock}, ${cand.revived} dead->live) needs ${cand.size} seats, ${a.beltCap - belt} free -> holding other launches, parking only what the holder can't keep\n")
                }
                if (now - w.since > seatWaitMaxMs()) {
                    seatWaitCooldown[k] = now + 25_000; seatWait = null
                    log.append("SEAT WAIT gave up after ${(now - w.since) / 1000}s (${w.what}): playing normally for a while\n")
                } else {
                    seatWait = w
                    log.append("SEAT WAIT ${(now - w.since) / 1000}s: ${w.what} needs ${w.seats} seats, ${a.beltCap - belt} free\n")
                    return null
                }
            } else if (seatWait != null) {
                val w = seatWait!!
                val playable = oks.any { tapKey(leadOf(it)) == w.key }
                log.append("SEAT WAIT over (${w.what}): ${if (playable) "it fits now" else "no longer the key move"} after ${(now - w.since) / 1000}s\n")
                seatWait = null
            }
        }
        if (followWait) { log.append("  (solver: planned move not safe yet — waiting for the belt)\n"); return null }
        // ---- v1.77 ROOM WAIT
        var roomHold = false
        run {
            val k = roomBlocked.maxByOrNull { it.unlock + 20 * it.revived }
            val kk = k?.let { tapKey(leadOf(it)) }
            // (only while jellies ride the belt: with an empty belt waiting can't change anything -> never a dead end)
            if (k != null && belt > 0 && kk !in seatWaitCooldown && oks.none { it.key && it.mv.deckGroup >= 0 }) {
                val w = roomWait?.takeIf { it.key == kk } ?: SeatWait(kk!!, k.size, now, k.js.joinToString("+") { it.key + ":" + (it.ammo ?: "?") }).also {
                    log.append("ROOM WAIT start: ${it.what} opens targets (unlock +${k.unlock}, ${k.revived} dead->live) but holder $holderNow + returning $reservedSlots + ${k.size} > $capTotal -> no new low-yield deck pulls until it fits\n")
                }
                if (now - w.since > seatWaitMaxMs()) {
                    seatWaitCooldown[kk!!] = now + 25_000; roomWait = null
                    log.append("ROOM WAIT gave up after ${(now - w.since) / 1000}s (${w.what})\n")
                } else {
                    roomWait = w; roomHold = true
                    val before = oks.size
                    oks.removeAll { it.mv.deckGroup >= 0 && !it.sure && !it.key }
                    @Suppress("UNCHECKED_CAST") (relaxed as MutableList<Ok>).removeAll { it.mv.deckGroup >= 0 && !it.sure && !it.key }
                    // v1.79: a dig is a may-return deck pull that hits nothing — exactly what the wait holds back
                    digs.clear()
                    if (oks.size < before) log.append("ROOM WAIT ${(now - w.since) / 1000}s: ${before - oks.size} new may-return deck pull(s) held back for ${w.what}\n")
                }
            } else if (roomWait != null) { log.append("ROOM WAIT over (${roomWait!!.what}) after ${(now - roomWait!!.since) / 1000}s\n"); roomWait = null }
        }
        // learning: a move that lost from this exact position on an earlier attempt is skipped if anything else is OK
        // a learned "don't" overrides the solver: if it forbids the planned move, choose among all safe moves
        if (avoid.isNotEmpty() && oks.any { keyOf(leadOf(it)) in avoid } && oks.size < allOks.size) {
            oks.clear(); oks.addAll(allOks)
            // v1.79: the restore must not bring back the deck pulls the ROOM WAIT is holding back
            if (roomHold) oks.removeAll { it.mv.deckGroup >= 0 && !it.sure && !it.key }
        }
        val okKeys = allOks.map { keyOf(leadOf(it)) }
        val allowed = oks.filter { keyOf(leadOf(it)) !in avoid }
        if (avoid.isNotEmpty() && allowed.size < oks.size && allowed.isNotEmpty()) log.append("  (learned: avoiding $avoid here — it lost last time)\n")
        val pool = if (allowed.isNotEmpty()) allowed else oks
        val ranked2 = pool.sortedByDescending { rank(it) }
        var pick = ranked2.firstOrNull()
        lastAltKeys = okKeys.distinct()
        lastMargin = if (allOks.size >= 2) allOks.map { rank(it) }.sortedDescending().let { it[0] - it[1] } else 1e9
        if (pressure && pick != null) log.append("  (pressure: free=$freeAfterRes, preferring jellies that use up their ammo)\n")
        val idle = belt == 0 || stalled
        if (pick == null && idle) {
            // the soft rules vetoed everything but a safe move exists: never declare a dead end then
            @Suppress("UNCHECKED_CAST")
            pick = (relaxed as List<Ok>).maxByOrNull { it.score }
            if (pick != null) log.append("  (soft rules relaxed: best safe move${if (belt > 0) ", stalled ${stalledMs / 1000}s" else ""})\n")
        }
        if (pick == null && idle) {
            // nothing can hit anything: dig — send a deck jelly to the holder to reach the ones behind it
            @Suppress("UNCHECKED_CAST")
            pick = (digs as List<Ok>).maxByOrNull { it.score }
            if (pick != null) log.append("  (dig: nothing can hit, cycling a deck jelly to reach the next one${if (belt > 0) " — board unchanged for ${stalledMs / 1000}s, not waiting for the belt" else ""})\n")
        }
        if (pick == null && belt == 0) {
            // v1.70 (log 131755): holder 3 + nothing reachable + the only useful jelly roped deep -> STUCK stopped
            // the bot although sending a deck jelly to the holder (4 of 5, belt parking) would uncover the next one
            @Suppress("UNCHECKED_CAST")
            pick = (digsWide as List<Ok>).maxByOrNull { it.score }
            if (pick != null) log.append("  (dig with a fuller holder: nothing else is possible, need ${pick.size + holderNow})\n")
        }
        if (pick == null && belt == 0 && endAny.isNotEmpty()) {
            // endgame: overflow is impossible, so a launch costs nothing. The board read may simply be wrong
            // (few cubes left, odd colours) — try the jellies we have instead of declaring a dead end.
            @Suppress("UNCHECKED_CAST")
            pick = (endAny as List<Ok>).maxWithOrNull(compareBy<Ok>({ it.hits }, { it.score }))
            if (pick != null) log.append("  (endgame: no overflow possible, trying ${pick.js.joinToString("+") { it.key }} anyway)\n")
        }
        if (pick != null) {
            val mv = pick.mv; val js = pick.js
            val lead = js.firstOrNull { it.inHolder || it.row == 0 } ?: js.first()
            // v2.16 (refactor R4: TimedSim gets a VETO). A deck pull adds a unit: simulate the belt with and without it; if the
            // holder overflows ONLY with it, hold it back this frame. (Shadow scoreboard log 114711: timed model error 0.8 vs
            // lap model 1.0, n=74.) Holder / revive relaunches add nothing and are never vetoed. A pull vetoed 8 times in a
            // row while the board is stalled goes anyway (no endless wait).
            if (tsimVeto && !lead.inHolder && !lead.revive && pick.ammoKnown) {
                val v = tsimOverflowOnlyWith(a, b, pick.cls, pick.am, holderNow)
                if (v != null) {
                    val k = tapKey(lead)
                    vetoStreak = if (vetoKey == k) vetoStreak + 1 else 1; vetoKey = k
                    // a stall pull is the only progress left: one veto, then it goes (decide runs rarely while stalled)
                    val vetoLimit = if (stallPulls.any { it === mv }) 1 else 8
                    if (vetoStreak <= vetoLimit || !stalled) {
                        log.append("TSIM VETO ${lead.key}: $v -> not now (#$vetoStreak)\n")
                        return null
                    }
                    log.append("TSIM veto ignored for ${lead.key}: vetoed $vetoStreak times while stalled\n")
                } else vetoStreak = 0
            }
            val leftPred = Sim.lap(b, pick.cls, pick.am, gridPre.copyOf())
            launches += Launch(now, pick.cls, if (pick.ammoKnown) pick.am else null, leftPred, !pick.sure).also { l ->
                l.colors = pick.cls.map { c -> if (c in b.clusters.indices) b.clusters[c] else Rgb(0, 0, 0) }
                l.predHits = pick.hits
                l.predCells = cellsHit(b, pick.cls, pick.am, gridPre)
                if (pick.ammoKnown) l.tsimHits = shadowTsim(a, b, pick.cls, pick.am, pick.hits, holderNow, lead.key, log)
            }
            lastTapKey = tapKey(lead); lastStateSig = sig; lastTapAt = now; lastTapBelt = a.beltCount; lastTapCancelled = false
            lastTapD2 = if (!lead.inHolder && !lead.revive) a.deck2.firstOrNull { abs(it.x - lead.x) < 60 }?.color else null
            lastTapHolder = if (lead.inHolder) lead.index else -1; lastTapRevive = if (lead.revive) lead.index else -1; lastTapX = if (lead.inHolder || lead.revive) -1 else lead.x; lastTapSig = lead.numSig; lastTapColor = lead.color; lastTapAmmo = lead.ammo
            lastCols = if (mv.deckGroup >= 0) groups[mv.deckGroup].map { fronts[entCol[it]].x } else emptyList()
            return Decision(lead.x, lead.y, "plan d${best?.depth} cleared=${best?.cleared} hits=${pick.hits} ${if (pick.sure) "sure-empty" else "reserve ${pick.size}"}${if (js.size > 1) " (group ${js.size})" else ""}", lead, !pick.sure, lastCols)
        }
        if (belt > 0) return null           // wait for the belt, things will change
        if (hiddenHintNow.isNotEmpty() && hiddenDoubtSig != dsig && now - hiddenDoubtAt > 10_000) {
            hiddenDoubtSig = dsig; hiddenDoubtAt = now; hiddenDoubtArmed = true
            log.append("no safe move, but the rope behind ${hiddenHintNow.joinToString(",")} was only seen, not proven -> doubting it on the next frame\n")
            return null
        }
        log.append("STUCK: no safe move\n")
        return Decision(-1, -1, if (doomedAt > 0) "DOOMED" else "STUCK", null, false)
    }

    private fun components(js: List<Jelly>): List<List<Jelly>> {
        val seen = HashSet<Jelly>(); val out = ArrayList<List<Jelly>>()
        for (j in js) {
            if (j in seen) continue
            val comp = ArrayList<Jelly>(); val st = ArrayDeque<Jelly>(); st += j; seen += j
            while (st.isNotEmpty()) { val x = st.removeLast(); comp += x; for (o in x.links) if (o in js && o !in seen) { seen += o; st += o } }
            out += comp.sortedBy { it.index }
        }
        return out
    }

    // ---------------------------------------------------------------- belt tracking (where is everyone, how many shots left)
    private val beltSeen = ArrayList<Triple<Rgb, Int, Long>>()   // (colour, ammo, time) read on the belt late in the lap
    private val holderHint = arrayOfNulls<Int>(5)
    private val holderHintCol = arrayOfNulls<Rgb>(5)
    private var beltSpeed = 0f                                    // path units per ms, measured
    private var prevBelt: List<BeltJelly> = emptyList(); private var prevBeltT = 0L
    val speed: Float get() = if (beltSpeed > 0f) beltSpeed else Belt.length / lapEstimate

    /**
     * Called on every game frame. Measures the belt speed from how far the jellies moved, remembers the numbers
     * shown on jellies near the end of their lap, and gives a holder jelly whose number can't be read the number
     * it had on the belt just before it came back (the counter only goes down while it rides).
     */
    private var expBoard: Board? = null
    private var expCounts = IntArray(0)
    /** v2.29: cubes of this colour reachable right now (lane fronts), from the last full frame; -1 = unknown */
    fun exposureOf(c: Rgb): Int {
        val b = expBoard ?: return -1
        val i = b.clusters.indices.filter { b.clusters[it].dist(c) < 60 }.minByOrNull { b.clusters[it].dist(c) } ?: return 0
        return if (isNoHit(b.clusters[i])) 0 else expCounts.getOrElse(i) { 0 }
    }

    fun trackBelt(a: Analysis, now: Long, log: StringBuilder) {
        a.board?.let { b -> expBoard = b; expCounts = Sim.exposed(b, b.cells, b.clusters.size) }
        trackArrivals(a, now)      // v1.80: every full frame, so a close-up between two decisions is followed
        if (prevBelt.isNotEmpty() && now > prevBeltT) {
            val dt = now - prevBeltT
            val ds = a.belt.mapNotNull { bj -> prevBelt.map { bj.pos - it.pos }.filter { it in 5f..700f }.minOrNull() }
            if (ds.isNotEmpty() && dt in 60..2500) {
                val v = ds.sorted()[ds.size / 2] / dt
                if (v in 0.05f..2f) beltSpeed = if (beltSpeed == 0f) v else beltSpeed * 0.8f + v * 0.2f
            }
        }
        prevBelt = a.belt; prevBeltT = now
        for (bj in a.belt) { val am = bj.ammo; if (am != null && am > 0 && bj.pos > Belt.length - 900) beltSeen += Triple(bj.color, am, now) }
        beltSeen.removeAll { now - it.third > 5000 }
        // v1.99 (review): the holder closes up to the left, so a number remembered for slot i may now belong to the jelly in
        // slot i-1. A hint follows the colour: same slot or a slot to the right, same colour, each hint used once.
        val oldHint = holderHint.copyOf(); val oldCol = holderHintCol.copyOf(); val used = BooleanArray(5)
        for (i in 0 until 5) {
            val h = a.holder[i]
            holderHint[i] = null; holderHintCol[i] = null
            if (h == null) continue
            holderHintCol[i] = h.color
            if (h.ammo != null) { holderHint[i] = h.ammo; continue }
            val k = (i until 5).firstOrNull { k -> !used[k] && oldHint[k] != null && oldCol[k]?.let { it.dist(h.color) < 60 } == true }
            if (k != null) { used[k] = true; holderHint[i] = oldHint[k] }
            else beltSeen.filter { it.first.dist(h.color) < 60 }.maxByOrNull { it.third }?.let { holderHint[i] = it.second }
            if (holderHint[i] != null) { h.ammo = holderHint[i]; log.append("holder ${h.key}: number unreadable, using ${holderHint[i]}\n") }
        }
        log.append("belt speed=%.3f u/ms lap≈%.1fs incoming≤1.2s=${incoming(a, 1200)}\n".format(speed, Belt.length / speed / 1000f))
    }

    /** belt jellies (units) that will come back within [withinMs] (a jelly showing 0 shots left vanishes instead) */
    fun incoming(a: Analysis, withinMs: Long): Int =
        a.belt.count { bj -> (Belt.length - bj.pos) / speed <= withinMs &&
            // v1.99 (review): a twin member at 0 keeps riding with its partner and comes back with it (user rule)
            ((bj.ammo ?: 1) > 0 || a.belt.any { o -> o !== bj && (o.ammo ?: 1) > 0 && kotlin.math.abs(o.pos - bj.pos) < 170f }) }

    /**
     * Belt-parking reflex: the holder is getting full -> send one holder jelly (group) straight back onto the belt.
     * Prefers jellies that can hit something; otherwise it just parks (rides a lap, comes back, gets sent again).
     */
    fun reflex(a: Analysis, now: Long, log: StringBuilder, fewestSeats: Boolean = false): Jelly? {
        val b = a.board ?: return null
        if (lastTapKey != null && now - lastTapAt < 700) return null      // let the last planned tap be checked first
        val hold = a.holder.filterNotNull()
        if (hold.isEmpty()) return null
        val room = a.beltCap - a.beltCount
        val exp = Sim.exposed(b, b.cells, b.clusters.size)
        // v1.79: a partner waiting in the revive row leaves with it and needs a seat too (else the tap only tugs the rope)
        fun seats(g: List<Jelly>) = g.size + g.sumOf { j -> j.links.count { it.revive } }
        val cand = components(hold).filter { g -> g.size <= 3 && seats(g) <= room && g.any { (it.ammo ?: 1) > 0 } }   // v2.07: > 3 = misread rope
        // v1.79: a colour that just went round and hit nothing (model mismatch) has no real potential: it may still be
        // parked when nothing else can be, but it no longer wins as "the one that can hit something" (log 150650 15:00:20)
        fun pot(gg: List<Jelly>) = gg.sumOf { j -> if (j.cluster in exp.indices && !isNoHit(b.clusters[j.cluster])) minOf(j.ammo ?: 5, exp[j.cluster]) else 0 }
        // v1.76: every parked unit frees one holder slot for one seat; a group that hits nothing ties up several seats
        // for nothing -> among equals prefer the smaller group (during a SEAT WAIT: always the fewest seats)
        val g = (if (fewestSeats) cand.minWithOrNull(compareBy<List<Jelly>>({ seats(it) },{ -pot(it) }, { -it.maxOf { j -> holderSince[j.index] } }))
            else cand.maxWithOrNull(compareBy<List<Jelly>>({ pot(it) }, { gg -> -seats(gg) }, { gg -> gg.maxOf { holderSince[it.index] } }))) ?: return null
        // the jelly being re-sent has just come back: release the reservation of the launch it came back from
        for (j in g) {
            val col = j.color
            val old = launches.filter { l -> l.reserved && now - l.t > lapEstimate * 0.6 && l.colors.any { it.dist(col) < 60 } }.minByOrNull { it.t }
            if (old != null) { launches.remove(old); log.append("reflex: $old came back\n") }
        }
        val cls = g.map { it.cluster }.toIntArray(); val am = g.map { it.ammo ?: 5 }.toIntArray()
        val left = Sim.lap(b, cls, am, b.cells.copyOf())
        launches += Launch(now, cls, g.map { it.ammo ?: 5 }.toIntArray(), left, true).also { l ->
            l.colors = g.map { it.color }; l.predHits = am.sum() - left.sum()
            l.predCells = cellsHit(b, cls, am, b.cells)
            if (g.all { it.ammo != null }) l.tsimHits = shadowTsim(a, b, cls, am, l.predHits ?: 0, hold.size, "reflex " + g.first().key, log)
        }
        // v1.80: do NOT clear lastTapKey here: a quick re-send right after a planned tap used to cancel that tap's
        // effect check, so a dead tap was never noticed (never TETHERED) and was repeated every few seconds (log 161817)
        lastReflexAt = now
        log.append("reflex: re-send ${g.joinToString("+") { it.key + ":" + (it.ammo ?: "?") }} (predicted hits ${am.sum() - left.sum()})\n")
        return g.first()
    }

    /** the last planned tap has had time to show its effect */
    fun tapSettled(now: Long) = lastTapKey == null || now - lastTapAt >= 650

    /**
     * The game was paused (Claw view open) for [d] ms: nothing on the belt moved, so every remembered time
     * is shifted forward — launch ages, arrival times and the tap-effect timer stay true to the game's clock.
     */
    fun shiftTime(d: Long) {
        if (d <= 0) return
        for (l in launches) l.t += d
        for (i in 0 until 5) if (holderSince[i] > 0) holderSince[i] += d
        if (lastTapAt > 0) lastTapAt += d
        if (prevBeltT > 0) prevBeltT += d
        for (i in beltSeen.indices) beltSeen[i] = Triple(beltSeen[i].first, beltSeen[i].second, beltSeen[i].third + d)
        for (k in banned.keys.toList()) banned[k] = banned[k]!!.let { it.first to it.second + d }
        // v1.79: these clocks ran on through the pause too: the stall watch (a think pause of up to 8 s made the
        // board look "stalled" -> soft rules relaxed, digs, rainbow thrown), the seat/room wait timers and their
        // cooldowns, and the reflex time (compared with lastTapAt in the tap-effect check)
        if (progAt > 0) progAt += d
        if (hiddenDoubtAt > 0) hiddenDoubtAt += d
        if (lastReflexAt > 0) lastReflexAt += d
        seatWait?.let { it.since += d }; roomWait?.let { it.since += d }
        for (k in seatWaitCooldown.keys.toList()) seatWaitCooldown[k] = seatWaitCooldown[k]!! + d
    }

    /**
     * Fast reflex (no analysis): jellies of [colors] just landed in the holder and are sent straight back.
     * A linked group (twins/triplets) lands and leaves together, so it is booked as one launch of all members.
     */
    fun reflexQuick(colors: List<Rgb>, now: Long, log: StringBuilder) {
        val released = ArrayList<Launch>()
        for (c in colors) {
            val old = launches.filter { l -> l.reserved && l !in released && now - l.t > lapEstimate * 0.5 && l.colors.any { it.dist(c) < 70 } }.minByOrNull { it.t }
            if (old != null) { launches.remove(old); released += old }
        }
        launches += Launch(now, IntArray(colors.size) { -1 }, null, null, true).also { l -> l.colors = colors; l.predHits = 0 }
        // v1.80: do NOT clear lastTapKey here: a quick re-send right after a planned tap used to cancel that tap's
        // effect check, so a dead tap was never noticed (never TETHERED) and was repeated every few seconds (log 161817)
        lastReflexAt = now
        log.append("quick reflex: re-send ${colors.joinToString("+")}${if (released.isNotEmpty()) " (came back: $released)" else ""}\n")
    }

    /** the decision was not carried out (screen changed while thinking): forget its launch bookkeeping */
    fun undoLast(now: Long) {
        if (launches.isNotEmpty() && launches.last().t == now) launches.removeAt(launches.size - 1)
        lastTapKey = null; lastTapAt = 0L
    }

    /** v1.80: holder occupants in slot order with the time each one landed (follows a jelly when the holder closes up) */
    private var holdTok = ArrayList<Pair<Rgb, Long>>()
    private val jellyArr = LongArray(5)
    private fun trackArrivals(a: Analysis, now: Long) {
        val next = ArrayList<Pair<Rgb, Long>>(); var p = 0
        for (i in 0 until 5) {
            val c = a.holder[i]?.color ?: continue
            var k = p; while (k < holdTok.size && holdTok[k].first.dist(c) >= 60) k++
            val t = if (k < holdTok.size) { p = k + 1; holdTok[k].second } else now
            jellyArr[i] = t; next += c to t
        }
        holdTok = next
    }

    private var progTotal = -1; private var progAt = 0L; private val progWin = ArrayDeque<Int>()
    fun reset() { holdTok.clear(); seatWait = null; roomWait = null; seatWaitCooldown.clear(); progTotal = -1; progWin.clear(); noHit.clear(); arrivedPool.clear(); holderPrev = -1; launches.clear(); banned.clear(); banSeats.clear(); seatRetry.clear(); tetherNeed.clear(); effAt = -100_000L; hiddenDoubtSig = null; hiddenDoubtAt = -100_000L; lastTapKey = null; advancedColumns.clear(); doomedStreak = 0 }
    fun resetLevel() { reset() }
}
