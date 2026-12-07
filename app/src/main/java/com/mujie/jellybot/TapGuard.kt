package com.mujie.jellybot

/**
 * v2.08 (refactor R3, first piece): the last check before a planned DECK pull is tapped, without Android, so the JVM
 * replay runs exactly the same rule as the phone. (Holder / revive relaunches always pass: they add no unit.)
 *
 *  1. v1.96: the holder read just dropped by 2+ (jellies landing / moving) compared with the last 900 ms or the fast
 *     holder scan -> re-check instead of trusting the low number.
 *  2. v1.98: insertion timing: a new jelly takes its seat(s) for a lap, so landing jellies may have to wait in the
 *     holder: empty holder slots must be ≥ seats + learnt margin (dig mode: seats only), unless the endgame.
 */
class TapGuard {
    private val holdHist = ArrayDeque<Pair<Long, Int>>()
    private var heldKey: String? = null
    private var heldSince = 0L
    /** a one-off message for the log (read and cleared by the caller) */
    var note: String? = null

    /** every analysed game frame */
    fun observe(an: Analysis, now: Long) {
        if (an.screen != Screen.GAME) return
        holdHist.addLast(now to an.holder.count { it != null }); while (holdHist.size > 12) holdHist.removeFirst()
    }

    fun reset() { holdHist.clear(); heldKey = null; heldSince = 0L }

    /** null = the pull may go; else the reason it is held back. [quickN] = jellies the fast holder scan sees. */
    fun deckPull(an: Analysis, j: Jelly, now: Long, quickN: Int, margin: Int, desperate: Boolean, landing: Int): String? {
        if (j.inHolder || j.revive) {
            // v2.20: a holder single may not take the seats a waiting holder twin/triplet needs, unless the holder is
            // about to overflow (then something must go)
            val need = SeatReserve.holderGroupSeats(an)
            val hn0 = an.holder.count { it != null }
            if (j.links.isEmpty() && need >= 2 && an.beltFromCounter && maxOf(hn0, quickN) + landing < 5 &&
                an.beltCap - an.beltCount - 1 < need)
                return "insert ${j.key} (relaunch) held: a group of $need in the holder needs $need seats, ${an.beltCap - an.beltCount} free"
            return null
        }
        val hn = an.holder.count { it != null }
        val recentMax = holdHist.filter { now - it.first < 900 }.maxOfOrNull { it.second } ?: hn
        if (recentMax - hn >= 2 || quickN - hn >= 2)
            return "deck pull ${j.key} held back: holder read $hn but ${maxOf(recentMax, quickN)} a moment ago (landing jellies?) - re-check"
        val seatsN = 1 + j.links.size
        val holdNow = maxOf(hn, quickN)
        // v2.20 (log 133403, L61 13:33:41): holder had black10+white0 (twin) and orange8+blue0 was coming back; a deck
        // pull (red 40) took the 2nd-last seat -> belt 5/5 of singles that SPAM kept re-sending, no 2 seats ever came
        // free for a twin, the 5th holder slot filled -> Out of Space. A twin/triplet waiting in the holder reserves
        // its seats: a deck pull may not leave fewer free seats than that group needs.
        val groupNeed = SeatReserve.holderGroupSeats(an)
        if (groupNeed >= 2 && !desperate && an.beltFromCounter) {
            val freeSeats = an.beltCap - an.beltCount
            if (freeSeats - seatsN < groupNeed && !Planner.isEndgame(an, holdNow + an.beltCount)) {
                if (heldKey != j.key) { heldKey = j.key; heldSince = now }
                if (now - heldSince <= 8000)
                    return "insert ${j.key} held: a group of $groupNeed in the holder needs $groupNeed seats, $freeSeats free (pull takes $seatsN)"
                note = "insert ${j.key}: seat reservation for the holder group held it ${(now - heldSince) / 1000}s -> going anyway"
            }
        }
        val free = 5 - holdNow
        // v2.18 (log 122144, L61): the margin keeps room for jellies that will LAND from the belt. With the belt empty
        // (bc=0) and nothing landing it protected nothing, and a SURE-EMPTY red 20 (hits 20) waited 75 s with holder 3
        // until the user stopped the bot. Margin is capped by what can still land: belt riders + incoming.
        val riders = maxOf(an.beltCount, landing)
        val m = minOf(margin, riders)
        val need = if (desperate) seatsN else seatsN + m
        if (free < need && !Planner.isEndgame(an, holdNow + an.beltCount)) {
            // still a guard against a stall: the same pull held back for 8 s with nothing changing -> let it go
            if (heldKey != j.key) { heldKey = j.key; heldSince = now }
            if (free >= seatsN && now - heldSince > 8000) {
                heldKey = null
                note = "insert ${j.key}: held back ${(now - heldSince) / 1000}s (free $free, riders $riders) -> going anyway"
                return null
            }
            return "insert ${j.key} timed later: holder free $free (holder $holdNow, landing $landing, belt ${an.beltCount}) < seats $seatsN + margin $m"
        }
        heldKey = null
        return null
    }
}

/**
 * v2.19 (refactor R3: seat reservation); v2.20: a twin/triplet waiting in the holder reserves its seats too. While the Planner holds a SEAT WAIT for a key group, a seat freed by a jelly
 * coming back belongs to that group. Log 114711 (10:53, 10:59): during SEAT WAIT the SPAM re-send fired at holder 3–4
 * ("pressure" = holder 3 + 2 coming back) and put the returning jelly straight back on the belt 2–6 times, so the free
 * seats never reached the 2–3 the key group needed (14 s wait, then Out of Space; 11 s wait, then gave up).
 * With a reservation only a real overflow (more jellies than holder slots) may take a seat, and then the group
 * needing the fewest seats goes.
 */
object SeatReserve {
    /** should the SPAM re-send fire? [n] = holder jellies, [soonIn] = jellies landing within ~0.9 s, [reserved] = seats held */
    fun spamPressure(n: Int, soonIn: Int, reserved: Int): Boolean =
        if (reserved > 0) n + soonIn >= 6
        else n >= 5 || (n >= 4 && soonIn >= 1) || (n >= 3 && soonIn >= 2)

    /** largest rope group (2–3 jellies) sitting in the holder, 0 if none */
    fun holderGroupSeats(an: Analysis): Int =
        an.holder.filterNotNull().filter { it.links.isNotEmpty() }.maxOfOrNull { (1 + it.links.size).coerceAtMost(3) } ?: 0

    /** order SPAM candidates: under a reservation fewest seats first (then newest); otherwise newest first */
    fun order(cands: List<Int>, seatsOf: (Int) -> Int, since: (Int) -> Long, reserved: Int): List<Int> =
        if (reserved > 0) cands.sortedWith(compareBy<Int>({ seatsOf(it) }, { -since(it) })) else cands.sortedByDescending { since(it) }
}
