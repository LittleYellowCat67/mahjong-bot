package com.mujie.jellybot

/**
 * v2.12 — refactor R4 (shadow): a time-based simulation of everything on the belt at once.
 *
 * Sim.lap() simulates one launch for a whole lap as if nothing else were riding. The real game runs all riders together:
 * a jelly ahead clears a cube that another one was going to hit, a returning group needs its holder slots at the moment
 * it arrives, seats free up when a single jelly runs out. TimedSim steps every rider one lane step at a time (all ride
 * at the same speed), front-most first, using the user-confirmed rules (12/02):
 *   1. a twin/triplet member at 0 ammo keeps riding with its partner and takes a holder slot when it comes back;
 *      the group only vanishes when every member is at 0;
 *   2. a single jelly at 0 ammo vanishes at once and frees its seat;
 *   3. a group comes back ONE MEMBER AT A TIME ([returnGapMs] apart — to be learnt, starts small);
 *   4. a net blocks its lane (NET cells stop shots, as Sim.lap).
 * The holder overflowing (more than 5) at any return is the hard failure.
 *
 * Shadow mode: the planner still decides; BotService logs what TimedSim predicts for the chosen launch ("TSIM …") so the
 * predictions can be checked against what really happens before it is allowed to decide anything.
 */
class TimedSim(private val b: Board, scale: Float, yOff: Int, private val speed: Float) {
    /** lane faced at each step along the belt path (Belt.lanes encoding) */
    val lanes: IntArray = Belt.lanes(b, scale, yOff)
    /** one step = one cube pitch along the path, in path units, and in ms at the measured speed */
    private val stepU = b.pitch / scale
    val stepMs: Float = if (speed > 0f) stepU / speed else 60f

    /** a group riding together (members ride one after another, but are one unit for seats/returns) */
    class Rider(var pos: Float, val cl: IntArray, val ammo: IntArray, val tag: String) {
        var hits = 0
        /** hits until it first came back or vanished (comparable with the one-lap model) */
        var firstLapHits = -1
        var vanishedAt = -1L; var returnedAt = -1L
        val size get() = cl.size
        fun copy() = Rider(pos, cl, ammo.copyOf(), tag)
        override fun toString() = "$tag@${pos.toInt()}(${cl.indices.joinToString("+") { "${cl[it]}:${ammo[it]}" }})"
    }

    class Report(
        val riders: List<Rider>,
        /** (time ms, holder count after it) for every member landing in the holder */
        val landings: List<Pair<Long, Int>>,
        val peakHolder: Int,
        /** first time the holder went over 5, or -1 */
        val overflowAt: Long,
        /** time a seat is freed by a single jelly running out (rule 2) */
        val seatFrees: List<Long>,
        val grid: IntArray,
        /** groups the re-send policy sent out again */
        val resends: Int = 0
    ) {
        val overflow get() = overflowAt >= 0
        fun hitsOf(tag: String) = riders.filter { it.tag == tag }.sumOf { it.hits }
        fun firstLapHitsOf(tag: String) = riders.filter { it.tag == tag }.sumOf { if (it.firstLapHits >= 0) it.firstLapHits else it.hits }
    }

    /**
     * Run until every rider has vanished or come back (at most [horizonMs]). [holderNow] = jellies already in the holder.
     * [returnGapMs] = time between two members of a group landing. Nothing is re-sent during the run (worst case).
     */
    fun run(grid0: IntArray, riders0: List<Rider>, holderNow: Int, returnGapMs: Long = 120, horizonMs: Long = 20_000,
            reparkAt: Int = 99, reactMs: Long = 200, beltCap: Int = 5): Report {
        val grid = grid0.copyOf()
        val riders = riders0.map { it.copy() }.toMutableList()
        // re-send policy (belt parking / SPAM): a group that has fully landed is sent out again [reactMs] later when the
        // holder holds ≥ [reparkAt] and enough seats are free. reparkAt = 99 -> nothing is re-sent (worst case).
        val landedLeft = HashMap<Rider, Int>()       // members still to land, per returned group
        val parkable = ArrayList<Pair<Rider, Long>>() // fully landed groups and the time they may be re-sent
        val n = lanes.size
        val pathLen = n * stepU
        var holder = holderNow; var peak = holder; var overflowAt = -1L
        val landings = ArrayList<Pair<Long, Int>>(); val seatFrees = ArrayList<Long>()
        val pendingLand = ArrayList<Pair<Long, Rider>>()   // member landings not processed yet (time, its group)
        var resends = 0
        var tick = 0
        val maxTick = (horizonMs / stepMs).toInt().coerceAtLeast(1)
        while (tick < maxTick) {
            val t = (tick * stepMs).toLong()
            // members landing now (one by one)
            pendingLand.sortBy { it.first }
            while (pendingLand.isNotEmpty() && pendingLand[0].first <= t) {
                val (lt, g) = pendingLand.removeAt(0)
                holder++; landings += lt to holder
                if (holder > peak) peak = holder
                if (holder > 5 && overflowAt < 0) overflowAt = lt
                val left = (landedLeft[g] ?: 1) - 1; landedLeft[g] = left
                if (left == 0 && g.ammo.any { it > 0 }) parkable += g to (lt + reactMs)
            }
            // re-send what landed when the holder is getting full (newest first, like the bot / a human)
            if (holder >= reparkAt) {
                val seatsUsed = riders.filter { it.vanishedAt < 0 && it.returnedAt < 0 }.sumOf { it.size }
                val ready = parkable.filter { it.second <= t }.maxByOrNull { it.second }
                if (ready != null && seatsUsed + ready.first.size <= beltCap) {
                    parkable.remove(ready); holder -= ready.first.size
                    val g = ready.first; g.returnedAt = -1; g.pos = 0f; resends++
                }
            }
            val active = riders.filter { it.vanishedAt < 0 && it.returnedAt < 0 }
            if (active.isEmpty() && pendingLand.isEmpty() && parkable.none { holder >= reparkAt }) break
            for (r in active.sortedByDescending { it.pos }) {
                val k = (r.pos / stepU).toInt()
                if (r.pos >= 0f && k in 0 until n) {
                    val lane = lanes[k]
                    if (lane >= 0) for (m in r.cl.indices) {
                        if (r.ammo[m] <= 0 || r.cl[m] < 0) continue
                        val idx = Belt.first(b, grid, lane)
                        if (idx >= 0 && grid[idx] == r.cl[m]) { grid[idx] = -1; r.ammo[m]--; r.hits++ }
                    }
                    if (r.cl.all { it >= 0 } && r.ammo.all { it <= 0 }) {
                        r.vanishedAt = t; if (r.firstLapHits < 0) r.firstLapHits = r.hits
                        if (r.size == 1) seatFrees += t
                        continue
                    }
                }
                r.pos += stepU
                if (r.pos >= pathLen) {
                    r.returnedAt = t; if (r.firstLapHits < 0) r.firstLapHits = r.hits
                    landedLeft[r] = r.size
                    for (m in 0 until r.size) pendingLand += (t + m * returnGapMs) to r
                }
            }
            tick++
        }
        return Report(riders, landings, peak, overflowAt, seatFrees, grid, resends)
    }

    companion object {
        /**
         * Riders from what the analyser sees on the belt. Adjacent belt jellies can't be told apart from a twin, so each is
         * its own rider, except a 0-ammo jelly right next to a live one (a twin member keeps riding with its partner).
         * Unknown ammo -> [defaultAmmo].
         */
        fun fromBelt(a: Analysis, defaultAmmo: Int = 10): List<Rider> {
            val out = ArrayList<Rider>()
            val js = a.belt.sortedByDescending { it.pos }
            val used = HashSet<BeltJelly>()
            for (j in js) {
                if (j in used) continue
                used += j
                val mates = if ((j.ammo ?: 1) > 0) js.filter { o -> o !in used && o.ammo == 0 && kotlin.math.abs(o.pos - j.pos) < 170f } else emptyList()
                used += mates
                val all = listOf(j) + mates
                out += Rider(j.pos, all.map { it.cluster }.toIntArray(), all.map { it.ammo ?: defaultAmmo }.toIntArray(), "belt")
            }
            return out
        }
    }
}
