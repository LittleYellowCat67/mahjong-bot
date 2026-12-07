package com.mujie.jellybot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BotService : AccessibilityService() {
    companion object { @Volatile var instance: BotService? = null }

    private val ui = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("bot").apply { start() }
    private val bg = Handler(worker.looper)
    @Volatile private var running = false
    /**
     * v2.32: the control bar (auto-hide) and the fixed remaining-cubes counter (user 12/07). v1.71: their screen rectangles
     * are masked out of the board read (the bar used to be read as dark cubes).
     */
    private lateinit var ov: Overlay
    private fun maskRects(): List<IntArray> = if (::ov.isInitialized) ov.maskRects() else emptyList()
    /** v2.32 timelapse (replaces the continuous recording) */
    private lateinit var lapse: LapseRecorder
    /** no timelapse shots until then (our own pause / Claw view opening or closing: frames half covered) */
    private var lapseQuietUntil = 0L
    private fun lapseQuiet(ms: Long) { lapseQuietUntil = maxOf(lapseQuietUntil, System.currentTimeMillis() + ms) }
    private var lastPkg = ""
    private var unknownSince = 0L
    private var stuckCount = 0
    private val planner = Planner()
    private var analyzer = Analyzer()
    private var levelsDone = 0
    private var lastTotal = -1
    private var lastWaitSave = 0L
    private var steps = 0
    private var stableKey = ""
    private var stableSince = 0L
    private var waitingSince = 0L
    private var endKey = ""; private var endSince = 0L
    private var growFrames = 0
    private lateinit var mem: LevelMemory
    private lateinit var lessons: Lessons
    private var lostThisLevel = false
    private var lastGameAn: Analysis? = null
    private var staleCount = 0
    private var lastReflex = 0L
    private var lastClawClose = 0L
    private var lastScreen = Screen.UNKNOWN
    private var prevOcc: Array<Rgb?> = arrayOfNulls(5)
    private val occSince = LongArray(5)
    private val quickTapAt = LongArray(5)
    /** true while a pause-to-think goes through the game's own pause button (no Claw left) */
    private var thinkByPause = false
    private var thinkTapAt = 0L
    private var quitConfirmTries = 0
    private var frameGrabMs = 0L
    private var uselessThinks = 0; private var thinkCooldownUntil = 0L

    /** The game is frozen (Claw view or pause menu): plan the frozen position with plenty of time. */
    private fun p0() = getSharedPreferences("cfg", 0)
    /** v2.30: no return may land while the game is not yet frozen: measured Claw freeze time + 400 ms (at most [cap]) */
    private fun freezeGuardMs(cap: Long) = (p0().getLong("pauseMsClaw", 1300L) + 400).coerceIn(700L, cap)
    /** [frozenAt] = grab time of the FIRST frame that showed the frozen view (the Claw view may still be opening then) */
    private fun thinkWhilePaused(how: String, frozenAt: Long = frameGrabMs) {
        val fz = thinkFrozen ?: return
        if (pendingDecision != null) return
        thinkFrozen = null
        val p = prefs()
        // v2.14 (user 12/02: "the pause button and the Claw both pause — is there a time difference?"): measure it
        // v2.32 (log 20261207: "froze the game 0ms after the tap" in all 206 measurements, prefs pauseMsClaw=0 / pauseMsButton=0): step()
        // never set frameGrabMs (only observeStep did), so took = 0 - tap -> 0. Every think then chose the Claw view
        // (0 <= 0 + 150) and the freeze guard shrank to its 700 ms minimum. Measured from the real grab time now.
        val took = (frozenAt - thinkTapAt).coerceIn(0L, 5_000L)
        val k = if (how.contains("Claw")) "pauseMsClaw" else "pauseMsButton"
        val avg = if (frozenAt <= 0L || thinkTapAt <= 0L) p0().getLong(k, took) else p0().getLong(k, took).let { (it * 3 + took) / 4 }
        p0().edit().putLong(k, avg).apply()
        BotLog.add("pause-to-think: $how froze the game ${took}ms after the tap (average $avg ms; claw ${p0().getLong("pauseMsClaw", -1)} / button ${p0().getLong("pauseMsButton", -1)})")
        BotLog.ctx.nextDecision()
        att?.let { it.thinks++ }
        val tsb = StringBuilder("THINK (game paused by $how)\n")
        planner.lostBefore = mem.hasLost; planner.thinkHarder = true; planner.fastMs = 0L; lessons.apply(planner)
        planner.capTotal = if (p.getBoolean("beltParking", true)) analyzer.seatCap + 3 else 5
        planner.solveMs = 8000
        val t0 = System.currentTimeMillis()
        val d = planner.decide(fz, thinkStart, tsb, mem.future(fz), mem.avoidNow(fz), mem::moveKey)
        pendingDecision = d; pendingKey = looseKey(fz); pendingFrozen = fz
        BotLog.add("$tsb(thought ${System.currentTimeMillis() - t0}ms) -> ${d?.jelly ?: d?.reason ?: "wait"}")
        if (d?.jelly == null) uselessThinks++
    }
    private var clawCancelTries = 0
    private var lastQuick = 0L
    private var lastClawTap = 0L
    private var errStreak = 0
    private var beltEst = 0; private var beltCapEst = 5
    // tap verification: did the last quick tap really leave the holder?
    private var spamTarget: Pair<Int, Rgb>? = null; private var spamSince = 0L; private var lastSpam = 0L
    private var spamGaveUp: Rgb? = null; private var spamGaveUpAt = 0L; private var lastGameAnAt = 0L
    private var vSlot = -1; private var vColor: Rgb? = null; private var vAt = 0L; private var vFree = -1
    private var noEffect = 0; private var holdOffUntil = 0L
    /** colours that have a cube a jelly can hit right now (from the last full analysis) */
    private var exposedColors: List<Rgb> = emptyList()
    /** v1.60: exposed (hittable now) cube count per cluster of the last full analysis */
    private var exposedCount = IntArray(0)
    private var lastRopeWaitLog = 0L
    private var lastAdDoubt = 0L
    private var growSince = 0L
    private var lastFireworkTap = 0L
    private var lastFireworkX = -1
    private var fireworkTries = 0
    private var lastFireworkY = -1
    private var rainbowFrontSince = 0L
    private var lastOtherLog = 0L
    private var lastDimLog = 0L
    /** v1.96: (time, holder count) of the last full reads */
    /** v2.08: the deck-pull check, shared with the JVM replay */
    private val guard = TapGuard()
    private var lastGroupWaitAt = -100_000L
    private var lastInsertAt = 0L; private var insertPending = false; private var lastInsertLog = 0L
    // v1.98: new key (the old one learnt on a wrong formula), start 1, step -0.2 per success
    private fun insertMargin() = prefs().getFloat("insertMargin2", 1f)
    private fun setInsertMargin(v: Float) { prefs().edit().putFloat("insertMargin2", v).apply() }
    /** v1.95: dig mode after a long stall (see the dead-end check) */
    private var desperate = false; private var desperateAt = 0L
    private var adEndedAt = 0L
    private var levelTier = -1
    /**
     * v1.90 (user 12/01): our own pauses (pause-to-think / Claw peek) are cut from the video. v2.32: the timelapse only
     * shoots plain game frames; this keeps it quiet while the pause menu / Claw view fades in and out.
     */
    private fun muteRec() { lapseQuiet(1_500); lapse.gap() }
    private var prevScreen: Screen? = null
    private fun screenChanged(scr: Screen) {
        val prev = prevScreen; prevScreen = scr
        if ((prev == Screen.PAUSE || prev == Screen.CLAW) && scr == Screen.GAME) lapseQuiet(700)
        if (scr != Screen.GAME) lapse.gap()
        // v2.32: the counter stays through our own pause / Claw view (no flicker), and goes for menus, popups, ads, results
        if (scr != Screen.GAME && scr != Screen.CLAW && scr != Screen.PAUSE) ov.setRemaining(null)
    }

    /** v2.32 (user 12/07: "每一關的開始、結束及結果"): one attempt of a level, for LEVEL_START / LEVEL_END and the timelapse */
    private class Attempt(val level: String, val no: Int, val startAt: Long, val cubes0: Int, val known: String, val rules: String) {
        var taps = 0; var quick = 0; var spam = 0; var reflex = 0; var thinks = 0; var revives = 0; var noEffect = 0
        var decisions = 0; var waits = 0; var lastCubes = cubes0
    }
    private var att: Attempt? = null
    /** v2.32: what a planned tap should change, checked on the next analysed frame (DIFF event) */
    private class Pending(val id: Int, val move: String, val at: Long, val holder: String, val deck: String, val belt: Int, val cubes: Int, val expect: String)
    private var pendingDiff: Pending? = null
    private fun holderSig(a: Analysis) = a.holder.joinToString(" ") { it?.let { j -> "${Palette.jelly(j.color) ?: "?"}${j.ammo ?: "?"}" } ?: "-" }
    private fun deckSig(a: Analysis) = a.deck.joinToString(" ") { "${Palette.jelly(it.color) ?: "?"}${it.ammo ?: "?"}" }

    private fun startAttempt(level: String, an: Analysis) {
        val b = an.board
        val a = Attempt(level, mem.attempt, now0(), b?.total ?: 0, mem.summary().substringAfter("known=", "-").substringBefore(" "), mem.summary().substringAfter("rules=", "0"))
        att = a; pendingDiff = null
        BotLog.ctx.enterLevel(level, mem.attempt)
        BotLog.event("LEVEL_START", "level" to level, "attempt" to mem.attempt, "cubes" to (b?.total ?: -1), "board" to (b?.let { "${it.cols}x${it.rows}" }),
            "colours" to (b?.clusters?.size ?: 0), "tier" to levelTier, "deckFront" to an.deck.size, "known" to a.known, "rules" to a.rules,
            "memColours" to mem.colourTrust(), "lessons" to lessons.summary(), "lapse" to (if (lapse.settings.enabled) "on" else "off"))
    }

    /** the attempt is over: LEVEL_END with its numbers, the timelapse file is finished ([keepVideo]) */
    private fun endAttempt(result: String, ev: LapseEvent?, keepVideo: Boolean, extra: String = "") {
        val a = att ?: return
        att = null; pendingDiff = null
        val dur = (now0() - a.startAt) / 1000
        BotLog.event("LEVEL_END", "level" to a.level, "attempt" to a.no, "result" to result, "sec" to dur, "cubesStart" to a.cubes0,
            "cubesLeft" to a.lastCubes, "cleared" to (a.cubes0 - a.lastCubes), "decisions" to a.decisions, "taps" to a.taps, "quick" to a.quick,
            "spam" to a.spam, "reflex" to a.reflex, "thinks" to a.thinks, "waits" to a.waits, "revives" to a.revives, "noEffect" to a.noEffect,
            "lastFault" to (if (now0() - BotLog.lastFaultAt < 20_000) BotLog.lastFault else "-"), "note" to extra.ifEmpty { null },
            // v2.32: memory quality of this attempt — pointer moves by the Claw chain / view match, front rows that matched
            // nothing (overwritten), confirmed colours
            "memMoved" to mem.reanchored, "memOverwritten" to mem.overwritten, "memColours" to mem.colourTrust(),
            lvl = if (result == "WIN") LogLevel.INFO else LogLevel.WARN)
        lapse.endAttempt(result, ev, keepVideo)
        BotLog.ctx.leaveLevel()
    }

    /** v2.32 DECISION event (+ the DIFF snapshot): what was chosen, why, against which alternatives, how big the search was */
    private fun logDecision(an: Analysis, j: Jelly, reason: String, how: String, analyzeMs: Long, planMs: Long) {
        att?.let { it.decisions++; it.taps++ }
        val s = planner.stats
        val id = BotLog.ctx.decision
        val loc = java.util.Locale.US
        BotLog.event("DECISION", "id" to id, "move" to j.key,
            "jelly" to "${Palette.jelly(j.color) ?: j.color.toString()}${j.ammo ?: "?"}${if (j.links.isNotEmpty()) "+rope" else ""}",
            "how" to how, "reason" to reason.take(140), "score" to "%.0f".format(loc, planner.lastBestScore),
            "margin" to (if (planner.lastMargin > 1e8) "-" else "%.0f".format(loc, planner.lastMargin)), "alts" to planner.lastAltKeys.take(6),
            "cands" to s.cands.take(6), "rootMoves" to s.rootMoves, "nodes" to s.nodes, "depth" to s.depth, "pruned" to s.pruned,
            "searchMs" to s.ms, "capped" to s.timeCapped, "solver" to s.solver, "solverSims" to s.solverSims, "colourRepair" to s.repaired,
            "analyzeMs" to analyzeMs, "planMs" to planMs, "belt" to "${an.beltCount}/${an.beltCap}", "holder" to an.holder.count { it != null },
            "cubes" to (an.board?.total ?: -1))
        val exp = Regex("hits=(\\d+)").find(reason)?.groupValues?.get(1)?.let { "hits=$it" } ?: ""
        pendingDiff = Pending(id, j.key, now0(), holderSig(an), deckSig(an), an.beltCount, an.board?.total ?: -1, exp)
    }

    /** v2.32 DIFF event: the state ~0.5 s after a planned tap against the state before it (and what the plan expected) */
    private fun checkDiff(an: Analysis, now: Long) {
        val p = pendingDiff ?: return
        if (now - p.at < 450) return
        pendingDiff = null
        if (now - p.at > 6000) return
        val h1 = holderSig(an); val d1 = deckSig(an); val c1 = an.board?.total ?: -1
        val changed = ArrayList<String>()
        if (h1 != p.holder) changed += "holder"
        if (d1 != p.deck) changed += "deck"
        if (an.beltCount != p.belt) changed += "belt"
        if (c1 != p.cubes) changed += "cubes"
        BotLog.event("DIFF", "id" to p.id, "move" to p.move, "afterMs" to now - p.at, "holder" to "[${p.holder}] -> [$h1]",
            "deckFront" to "[${p.deck}] -> [$d1]", "belt" to "${p.belt} -> ${an.beltCount}", "cubes" to "${p.cubes} -> $c1 (${c1 - p.cubes})",
            "expected" to p.expect.ifEmpty { "-" }, "changed" to (if (changed.isEmpty()) "NOTHING (tap had no effect?)" else changed.joinToString("+")),
            lvl = if (changed.isEmpty()) LogLevel.WARN else LogLevel.INFO)
    }

    /** a timelapse screenshot is due: hand the frame over (the lapse thread does the rest) */
    private fun lapseShot(img: Img, now: Long) {
        val a = att ?: return
        if (!lapse.due(now) || now < lapseQuietUntil || thinkFrozen != null || pendingDecision != null) return
        if (lastScreen != Screen.GAME || !analyzer.quickIsGame(img)) return
        lapse.onGameFrame(img, a.level, a.no, if (lastTotal >= 0) lastTotal else a.lastCubes, a.cubes0, maskRects(), now)
    }
    private var winHandled = false; private var claimX2Tries = 0; private var claimX2Pending = false
    private var screenBeforeAd: Screen? = null
    private val GAME_PKG = "com.moonactive.jellybusters"
    private var lastRainbowThrow = 0L

    /** v1.75: throw a rainbow drop (deck front, holder or revive row) if one is there and a belt seat is free */
    private fun throwRainbow(an: Analysis, why: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastRainbowThrow < 1500) return false
        if (!an.beltFromCounter || an.beltCount >= an.beltCap) return false
        val rb = an.deck.firstOrNull { it.rainbow } ?: an.holder.firstOrNull { it?.rainbow == true } ?: an.revive.firstOrNull { it.rainbow } ?: return false
        lastRainbowThrow = now
        BotLog.add("RAINBOW DROP at ${rb.key} -> joker: $why (seats ${an.beltCap - an.beltCount} free)")
        if (tap(rb.x, rb.y) && !rb.inHolder && !rb.revive) mem.fireworkGone(rb.x)
        status("丟彩色水滴（萬用）")
        return true
    }
    /** v1.61: holder numbers of a quick-reflex group when it was sent (colour signature -> numbers, board total) */
    private val quickSent = HashMap<String, Pair<List<Int?>, Int>>()

    private fun qkey(c: Rgb) = "${c.r / 12},${c.g / 12},${c.b / 12}"

    /** the holder slots that leave together with slot i (rope seen by the last full analysis, colours re-checked) */
    /** v1.75: a dead quick tap: colour, free seats then, already retried with more seats, holder+revive signature then */
    private class QT(val color: Rgb, val free: Int, val retried: Boolean, val sig: String)
    private val qTether = arrayOfNulls<QT>(5)
    private fun occSig(occ: Array<Rgb?>) = occ.joinToString("|") { it?.let { c -> "${c.r / 40},${c.g / 40},${c.b / 40}" } ?: "-" } +
        "/" + (lastGameAn?.revive?.size ?: 0)
    private fun tethered(i: Int, occ: Array<Rgb?>, qc: Pair<Int, Int>?): Boolean {
        val t = qTether[i] ?: return false
        if (occ[i] == null || occ[i]!!.dist(t.color) > 60 || occSig(occ) != t.sig) { qTether[i] = null; return false }
        if (!t.retried && qc != null && t.free >= 0 && qc.first > t.free) {
            BotLog.add("tethered slot $i: ${qc.first} seats free now (was ${t.free}) -> one more try")
            qTether[i] = QT(t.color, t.free, true, t.sig); return false
        }
        return true
    }
    private fun revivePartners(g: List<Int>, occ: Array<Rgb?>): Int =
        g.sumOf { idx -> lastGameAn?.holder?.getOrNull(idx)?.takeIf { it.color.dist(occ[idx]!!) < 60 }?.links?.count { it.revive } ?: 0 }

    private fun quickGroup(i: Int, occ: Array<Rgb?>): List<Int> {
        // v1.80: follow the ropes through the whole chain (log 161817: yellow-purple-green triplet, H0's own rope only
        // reaches H1, so the group came out as [0, 1] = 2 seats instead of 3)
        val h = lastGameAn?.holder ?: return listOf(i)
        fun ok(j: Jelly) = j.inHolder && occ.getOrNull(j.index)?.let { o -> o.dist(j.color) < 60 } == true
        val start = h.getOrNull(i)?.takeIf { it.color.dist(occ[i]!!) < 60 } ?: return listOf(i)
        val seen = linkedSetOf(start.index); val st = ArrayDeque(listOf(start))
        while (st.isNotEmpty()) { val x = st.removeLast(); for (o in x.links) if (ok(o) && seen.add(o.index)) st += o }
        return (seen + i).sorted()
    }

    private fun quickAmmo(g: List<Int>, occ: Array<Rgb?>): List<Int?> =
        g.map { idx -> lastGameAn?.holder?.getOrNull(idx)?.takeIf { it.color.dist(occ[idx]!!) < 60 }?.ammo }

    /**
     * v1.61 (log 101505, L22): the twin white 10 + pink 0 was re-sent on sight 4 times in a row and came back each
     * time with the same numbers. Two holes: the pink twin has NO ammo left (it only rides along) but its colour
     * was everywhere on the board, so it counted as "useful"; and a group that comes back with exactly the
     * numbers it left with made no progress, so sending it again on sight is a wasted lap.
     * Now: a group is worth re-sending on sight only if a member WITH ammo is useful (usefulNow), and not if it
     * came back unchanged since its last quick send (until ≥ 30 cubes of the board are cleared meanwhile).
     */
    private fun groupUseful(g: List<Int>, occ: Array<Rgb?>, log: StringBuilder): Boolean {
        val ammo = quickAmmo(g, occ)
        val sig = g.map { qkey(occ[it]!!) }.sorted().joinToString("+")
        val total = lastGameAn?.board?.total ?: 0
        val prev = quickSent[sig]
        if (prev != null && ammo.none { it == null } && prev.first.map { it ?: -1 }.sorted() == ammo.map { it ?: -1 }.sorted() && prev.second - total < 30) {
            log.append("not re-firing slots $g at once: came back with the same numbers ${ammo} (no progress)\n"); return false
        }
        return g.indices.any { k -> ammo[k] != 0 && usefulNow(occ[g[k]]!!, g[k], log) }
    }

    /**
     * v1.60 (user): "this colour can still clear 4 cubes, the jellies have 3 and 15 → the bot sent both, neither
     * reached 0, and both had to wait for other colours to uncover the rest". A returning jelly is re-fired on
     * sight only if its colour still has cubes left over after the same-colour jellies already riding the belt,
     * and — when such jellies ride — only if it can FINISH on what is left (ammo ≤ leftover). Otherwise it waits
     * in the holder (it is still fired when the holder gets full, by the normal reflex).
     */
    private fun usefulNow(c: Rgb, slot: Int, log: StringBuilder?): Boolean {
        val la = lastGameAn ?: return false
        val b = la.board ?: return false
        val k = analyzer.matchCluster(c, b.clusters)
        if (k < 0 || k >= exposedCount.size) return false
        if (planner.isNoHit(b.clusters[k])) return false
        val exp = exposedCount[k]
        if (exp <= 0) return false
        val own = la.holder.getOrNull(slot)?.takeIf { it.color.dist(c) < 60 }?.ammo
        // same-colour jellies on the belt, minus the one that just came back (it was still riding in the last
        // full analysis: the furthest along, preferably with the same number)
        val riders = la.belt.filter { it.cluster == k }.toMutableList()
        val me = riders.filter { own == null || it.ammo == null || it.ammo == own }.maxByOrNull { it.pos }
        if (me != null) riders.remove(me)
        val left = exp - riders.sumOf { it.ammo ?: 99 }
        // v1.76 (log 150650: pink 27 + yellow 0 re-sent on sight every lap for 1 hit, holding 2 seats): a lap is worth a
        // seat on sight only if it hits a few cubes or finishes the jelly
        val payoff = minOf(own ?: 5, left)
        val ok = left > 0 && (riders.isEmpty() || own == null || own <= left) && payoff >= minOf(own ?: 5, 3)
        if (!ok) log?.append("not re-firing $c at once: $exp exposed, ${riders.size} same-colour on belt (ammo ${riders.map { it.ammo ?: "?" }}), own ${own ?: "?"} -> left $left\n")
        return ok
    }
    private var lastEndgame = false
    /** holder size at which returning jellies are sent straight back out */
    private val reflexAt = 4
    // ---- pause-to-think: opening the Claw view pauses the game (and shows the deck). We freeze the last game
    // frame, think as long as needed while paused, close the view and play the move on the unchanged screen.
    private var thinkFrozen: Analysis? = null
    private var thinkStart = 0L
    private var pendingDecision: Decision? = null
    private var pendingKey = ""
    private var pendingFrozen: Analysis? = null
    private var lastThinkPause = 0L

    /** what is where (occupancy and colours), without the numbers */
    private fun looseKey(x: Analysis) = x.holder.joinToString("") { if (it == null) "-" else "o" } + "#" + x.deck.size + "#" + x.beltCount

    private fun screenKey(x: Analysis) = x.holder.joinToString("|") { it?.let { j -> "o${j.ammo}" } ?: "-" } + "#" +
        x.deck.size + ":" + x.deck.joinToString(",") { "${it.ammo}" } + "#" + x.beltCount
    private var levelKey: String? = null
    /** auto-restart sequence: 0 = off, 1 = pause tapped, 2 = quit tapped, 3 = confirm tapped */
    private var restartPhase = 0
    private var restartAt = 0L
    private var restartsThisLevel = 0
    private var clawCloseTries = 0
    private var popupTries = 0
    private var savedGap = 120L
    /** v2.03: id of the frame being handled (BotLog ring / incidents / trace) */
    private var curFrame = 0L
    /** v2.01: out of lives -> "Watch +1" ad for a life */
    private var lastLivesCloseX = 0L
    private var lifeAdPending = false; private var lifeAdWatched = false; private var lifeAdTries = 0; private var lastLifeAdTap = 0L
    // ---- v1.63: ads
    private lateinit var ads: AdCloser
    /** we tapped the yellow "Play On ▶" (watch an ad to revive) and the game isn't back yet */
    private var revivePending = false
    private var reviveTapAt = 0L
    /** taps on the yellow button for the current Out of Space (no ad loaded -> the dialog stays) */
    private var oosAdTries = 0
    private var revivesThisAttempt = 0
    private var peekedLevel: String? = null
    private var peekKnownBefore = -1
    private var peekGain = 1
    private var deckSincePeek = 0
    private var clawPrev: List<Pair<Int, List<Pair<Rgb, Int?>>>>? = null
    private var clawOffset = 0; private var clawScrolls = 0
    /** v2.32: first frame of the current Claw view (it is read only once it has settled) */
    private var clawSeenAt = 0L; private var clawFirstGrab = 0L

    /** rows the claw list moved between two reads (0 = not moved, -1 = can't tell) */
    private fun clawShift(a: List<Pair<Int, List<Pair<Rgb, Int?>>>>, b: List<Pair<Int, List<Pair<Rgb, Int?>>>>): Int {
        val votes = HashMap<Int, Int>()
        for ((x, pa) in a) {
            val pb = b.firstOrNull { kotlin.math.abs(it.first - x) < 60 }?.second ?: continue
            for (s in 0 until pa.size) {
                val ov = minOf(pa.size - s, pb.size); if (ov < 2) continue
                if ((0 until ov).all { k -> pa[k + s].first.dist(pb[k].first) < 50 }) { votes[s] = (votes[s] ?: 0) + 1; break }
            }
        }
        val best = votes.maxByOrNull { it.value } ?: return -1
        return if (best.value * 2 > a.size) best.key else -1
    }

    override fun onServiceConnected() {
        instance = this
        BotLog.init(this)
        mem = LevelMemory(this)
        lessons = Lessons(this)
        planner.returnGapMs = prefs().getLong("returnGapMs", 120L); savedGap = planner.returnGapMs
        // v2.10: the weights were learnt from losses that were mostly the bot's own faults (15 of the last 16 losses came
        // within 20 s of a dead tap / mismatch / misread): start them again from the defaults, once
        // v2.16 (user 12/02: "keep going unless it has already tried a lot of dead ends"): 3 restarts per level -> 10, once
        if (!prefs().getBoolean("restarts216", false)) {
            if (prefs().getInt("maxRestarts", 10) <= 3) prefs().edit().putInt("maxRestarts", 10).apply()
            prefs().edit().putBoolean("restarts216", true).apply()
        }
        if (!prefs().getBoolean("lessonsReset210", false)) {
            BotLog.add("lessons: reset to defaults (v2.10; was ${lessons.summary()})"); lessons.reset()
            prefs().edit().putBoolean("lessonsReset210", true).apply()
        }
        // v2.32: the pause timings measured by v2.30/v2.31 were always 0 (frameGrabMs bug): start again from the defaults
        if (!prefs().getBoolean("pauseMs232", false)) {
            BotLog.add("pause timings reset (v2.32; were claw ${prefs().getLong("pauseMsClaw", -1)} / button ${prefs().getLong("pauseMsButton", -1)} ms, measured wrongly)")
            prefs().edit().remove("pauseMsClaw").remove("pauseMsButton").putBoolean("pauseMs232", true).apply()
        }
        BotLog.compact = prefs().getBoolean("logCompact", false)
        ads = AdCloser(this)
        lapse = LapseRecorder(this) { ads.gamePkg.ifEmpty { GAME_PKG } }
        loadLapseSettings()
        ov = Overlay(this, object : Overlay.Callbacks {
            override fun onToggle() = toggle()
            override fun onShare() = shareLog()
            override fun onObserve() = toggleObserve()
            override fun onRectsChanged() { analyzer.mask = maskRects() }
        })
        ov.show()
        BotLog.add("accessibility connected")
        logSettings("service connected")
    }

    /** v2.32: timelapse settings from the app's settings screen (read again on every start) */
    private fun loadLapseSettings() {
        val p = prefs()
        lapse.configure(LapseSettings(
            enabled = p.getBoolean("lapse", true),
            intervalMs = (p.getFloat("lapseIntervalS", LapseSettings.INTERVAL_DEF_S.toFloat()) * 1000).toLong(),
            fps = p.getInt("lapseFps", LapseSettings.FPS_DEF),
            speed = p.getFloat("lapseSpeed", LapseSettings.SPEED_DEF.toFloat()).toDouble(),
            keepLost = p.getBoolean("lapseKeepLost", false),
        ))
    }

    private fun logSettings(why: String) {
        val s = lapse.settings
        BotLog.event("SETTINGS", "why" to why, "version" to (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Throwable) { "?" }),
            "logMode" to (if (BotLog.compact) "compact" else "full"), "lapse" to s.enabled, "intervalS" to s.intervalMs / 1000.0, "fps" to s.fps,
            "speed" to s.speed, "keepLost" to s.keepLost, "lapseSource" to lapse.source, "barHideMs" to ov.state.hideAfterMs,
            "thinkPause" to prefs().getBoolean("thinkPause", true), "peekClaw" to prefs().getBoolean("peekClaw", true),
            "beltParking" to prefs().getBoolean("beltParking", true), "spamResend" to prefs().getBoolean("spamResend", true))
    }

    /** v2.32: PERF line every minute (memory, timings, frame rate, log volume) */
    private var perfAt = 0L; private var perfFrames = 0L; private var perfBytes = 0L
    private fun perfTick(now: Long) {
        if (perfAt == 0L) { perfAt = now; perfFrames = BotLog.frameSeq; perfBytes = BotLog.bytesWritten; return }
        if (now - perfAt < 60_000) return
        val secs = (now - perfAt) / 1000.0
        val rt = Runtime.getRuntime()
        val s = BotLog.perf.snapshot()
        fun t(k: String) = s[k]?.let { "%.0f/%d/%d".format(java.util.Locale.US, it.avg, it.p95, it.max) } ?: "-"
        BotLog.event("PERF", "heapMB" to (rt.totalMemory() - rt.freeMemory()) / 1_048_576, "heapMaxMB" to rt.maxMemory() / 1_048_576,
            "nativeMB" to android.os.Debug.getNativeHeapAllocatedSize() / 1_048_576, "threads" to Thread.activeCount(),
            "fps" to "%.1f".format(java.util.Locale.US, (BotLog.frameSeq - perfFrames) / secs), "steps" to (s["step"]?.count ?: 0),
            "step_avg_p95_max" to t("step"), "analyze" to t("analyze"), "plan" to t("plan"), "lapse" to t("lapseMs"),
            "logKBmin" to "%.0f".format(java.util.Locale.US, (BotLog.bytesWritten - perfBytes) / 1024.0 / secs * 60), "repeatsSuppressed" to BotLog.suppressedRepeats,
            "gestureFails" to gestFailStreak, "lapseSource" to lapse.source)
        perfAt = now; perfFrames = BotLog.frameSeq; perfBytes = BotLog.bytesWritten
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val p = event.packageName?.toString() ?: return
            if (p != packageName) lastPkg = p
            if (::ads.isInitialized) ads.onWindow(p, event.className?.toString() ?: "", System.currentTimeMillis())
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        running = false; instance = null
        if (::lapse.isInitialized) { endAttempt("STOP", null, true, "service destroyed"); lapse.release() }
        if (::ov.isInitialized) ov.destroy()
        worker.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ overlay (v2.32: see Overlay.kt)
    /** [attention] = the bot stopped and the user has to do something: the hidden bar comes back by itself */
    private fun status(s: String, attention: Boolean = false) { if (::ov.isInitialized) ov.setStatus(s, running, observe, attention) }

    fun toggle() { if (running) stop(if (observe) "觀察結束" else "已暫停") else start() }

    // ------------------------------------------------------------------ v1.82 observe mode
    /**
     * User 11/30: "I took over and passed it — make a mode where the bot doesn't move, I play, and it keeps writing".
     * 👁: the bot never taps anything (no jellies, no buttons, no ads). It keeps reading every frame, records the
     * video (kept, tagged "user"), keeps the level memory learning from the user's play, and for every launch the
     * user makes it logs what the bot itself would have played in that position (a shadow planner that never taps).
     */
    @Volatile var observe = false; private set
    private val shadow = Planner()
    private var obsBase: Analysis? = null; private var obsBaseAt = 0L
    private var obsSuggest: Decision? = null; private var obsSuggestKey = ""; private var obsSuggestAt = 0L
    private var obsSuggestLog = ""; private var obsSuggestState = ""
    private var obsMoves = 0; private var obsSame = 0; private var obsEnded = ""

    fun toggleObserve() {
        if (running) { stop(if (observe) "觀察結束" else "已暫停"); return }
        if (CaptureService.instance == null) { status("請先在 App 內開始螢幕擷取"); return }
        observe = true; running = true; levelKey = null; obsBase = null; obsSuggest = null; obsSuggestKey = ""
        obsMoves = 0; obsSame = 0; obsEnded = ""; shadow.reset(); Ocr.reset()
        analyzer = Analyzer(prefs().getInt("yOff", 0)).also { a -> a.mask = maskRects() }
        BotLog.compact = prefs().getBoolean("logCompact", false); loadLapseSettings()
        BotLog.add("=== OBSERVE START (bot does not tap; the user plays)")
        logSettings("observe start")
        status("👁 觀察模式：你玩，我只記錄")
        bg.post(loop)
    }

    private fun jName(j: Jelly) = "${j.key} ${Palette.jelly(j.color) ?: j.color.toString()} ${j.ammo ?: "?"}"

    /** launches between two counter reads: deck fronts that left their column, holder jellies that left */
    private fun userMoves(a: Analysis, b: Analysis): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()       // (memory move key, description)
        for (f in a.deck) {
            if (f.ice != null || f.cloth || f.firework) continue
            val now = b.deck.firstOrNull { kotlin.math.abs(it.x - f.x) < 60 }
            val left = now == null || now.color.dist(f.color) > 60 || (now.ammo != null && f.ammo != null && now.ammo != f.ammo)
            if (left) out += mem.moveKey(f) to jName(f)
        }
        val still = b.holder.filterNotNull().toMutableList()
        for (h in a.holder.filterNotNull()) {
            val m = still.firstOrNull { it.color.dist(h.color) < 60 && (it.ammo == null || h.ammo == null || it.ammo == h.ammo) }
            if (m != null) still.remove(m) else out += mem.moveKey(h) to jName(h)
        }
        for (r in a.revive) if (b.revive.none { it.color.dist(r.color) < 60 }) out += "R" to jName(r)
        return out
    }

    private fun observeStep(): Long {
        val cap = CaptureService.instance ?: run { stop("螢幕擷取已停止"); return 0 }
        val img = cap.grab() ?: return 200
        frameGrabMs = System.currentTimeMillis()
        curFrame = BotLog.feed(img)
        val now = now0()
        // ads: never touched in this mode; just keep them out of the video
        if (ads.context(now) != AdCloser.Ctx.NONE) { lapse.gap(); ov.setRemaining(null); obsBase = null; status("👁 廣告中（不動作，等你關）"); return 600 }
        if (ads.inEpisode()) ads.endEpisode("game in front (observe)")
        lapseShot(img, now)
        val an = analyzer.analyze(img)
        if (an.screen != Screen.GAME) trace(an, now0(), "-", "")
        lastScreen = an.screen
        screenChanged(an.screen)
        if (an.screen != Screen.GAME) {
            obsBase = null
            val tag = when (an.screen) { Screen.WIN -> "user_win"; Screen.OUT_OF_SPACE -> "user_oos"; Screen.LEVEL_START, Screen.MENU -> "user_end"; else -> null }
            if (tag != null && obsEnded != tag) {
                obsEnded = tag
                BotLog.add("OBSERVE: ${an.screen} (${levelKey ?: "?"}) — your launches $obsMoves, same as the bot's choice $obsSame")
                BotLog.saveFrame(this, img, "user_" + an.screen.name.lowercase(), an.log)
                endAttempt(tag.uppercase(), when (an.screen) { Screen.WIN -> LapseEvent.WIN; Screen.OUT_OF_SPACE -> LapseEvent.LOSS; else -> null }, true, "observe mode: the user played")
                if (an.screen == Screen.WIN) { mem.clear(); levelKey = null }
                if (an.screen != Screen.OUT_OF_SPACE) { analyzer.resetGrid(); shadow.reset(); levelKey = null }
            }
            status("👁 觀察中（${an.screen}）")
            return 500
        }
        obsEnded = ""
        ads.markGame()
        val b = an.board ?: return 200
        ov.setRemaining(b.total)
        lastTotal = b.total; att?.let { it.lastCubes = b.total }
        val sb = StringBuilder()
        if (levelKey == null) {
            val lv = Ocr.readLevel(img)
            levelKey = if (lv != null) "L$lv" else "B${b.cols}x${b.rows}:${b.counts.sorted().joinToString(",")}"
            mem.begin(levelKey!!, an, sb); BotLog.add("OBSERVE level ${levelKey}\n$sb")
            startAttempt(levelKey!!, an)
        }
        // ---- the user's launches: the seat counter went up since the base frame
        val base = obsBase
        if (an.beltFromCounter) {
            if (base == null || !base.beltFromCounter) { obsBase = an; obsBaseAt = now }
            else if (an.beltCount > base.beltCount) {
                val mv = userMoves(base, an)
                val sug = obsSuggest
                val sugKey = sug?.jelly?.let { mem.moveKey(it) }
                val same = sugKey != null && mv.any { it.first == sugKey }
                obsMoves++; if (same) obsSame++
                val what = if (mv.isEmpty()) "(+${an.beltCount - base.beltCount} on the belt, not recognised)" else mv.joinToString(" + ") { it.second }
                val botTxt = sug?.jelly?.let { "${jName(it)} — ${sug.reason}" } ?: (sug?.reason ?: "wait")
                val line = "USER MOVE #$obsMoves: $what | bot would: $botTxt | ${if (same) "SAME" else "DIFFERENT"} | before: ${obsSuggestState}"
                BotLog.add(line)
                BotLog.saveFrame(this, img, if (same) "user_same" else "user_diff", line + "\n\n--- bot's view of the position before your move ---\n" + obsSuggestLog)
                val cols = mv.filter { it.first.startsWith("D") }.mapNotNull { m -> base.deck.firstOrNull { mem.moveKey(it) == m.first }?.x }
                if (cols.isNotEmpty()) mem.advance(cols)
                obsBase = an; obsBaseAt = now; obsSuggestKey = ""
            } else if (an.beltCount < base.beltCount || now - obsBaseAt > 1500) { obsBase = an; obsBaseAt = now }
        }
        mem.observe(an)
        if (mem.notes.isNotEmpty()) { sb.append(mem.notes); mem.notes.setLength(0) }
        mem.applyLinks(an, sb, planner::isTethered)
        // ---- what would the bot play here? (shadow planner, never taps; booked launch undone at once)
        val key = screenKey(an)
        if (key != obsSuggestKey && now - obsSuggestAt > 500) {
            val p = prefs()
            shadow.capTotal = if (p.getBoolean("beltParking", true)) analyzer.seatCap + 3 else 5
            shadow.fastMs = 300L; shadow.useSolver = false; shadow.thinkHarder = false
            val psb = StringBuilder()
            shadow.trackBelt(an, now, psb)
            val d = try { shadow.decide(an, now, psb, mem.future(an), emptySet(), mem::moveKey) } catch (e: Throwable) { psb.append("shadow error $e\n"); null }
            shadow.undoLast(now)
            obsSuggest = d; obsSuggestKey = key; obsSuggestAt = now
            obsSuggestState = "belt ${an.beltCount}/${an.beltCap} holder [${an.holder.joinToString(" ") { it?.let { j -> "${Palette.jelly(j.color) ?: "?"}${j.ammo ?: "?"}" } ?: "-" }}] board ${b.total}"
            obsSuggestLog = an.log + psb
        }
        status("👁 你出手 $obsMoves 次，和 bot 想法相同 $obsSame 次（剩 ${b.total}）")
        return 150
    }

    fun start() {
        if (CaptureService.instance == null) { status("請先在 App 內開始螢幕擷取"); return }
        observe = false
        keepScreenOn(true); livesWaitUntil = 0L
        running = true; unknownSince = 0; stuckCount = 0; planner.reset(); Ocr.reset(); restartPhase = 0; levelKey = null; peekedLevel = null
        analyzer = Analyzer(prefs().getInt("yOff", 0)).also { a -> a.mask = maskRects() }
        BotLog.compact = prefs().getBoolean("logCompact", false); loadLapseSettings()
        BotLog.add("=== START")
        logSettings("start")
        status("執行中…")
        bg.post(loop)
    }

    /** a lost attempt: learn for this level (moves) and for all levels (judgement) */
    private fun learnLoss(an: Analysis?) {
        val lb = StringBuilder(); mem.fail(lb)
        var dead = 0
        val b = an?.board
        if (b != null) {
            val exp = Sim.exposed(b, b.cells, b.clusters.size)
            dead = an.holder.count { j -> j != null && (j.cluster !in exp.indices || exp[j.cluster] == 0) }
        }
        // v2.10: only a loss that isn't explained by the bot's own mistake teaches the planner's weights (log 090407: 39
        // losses had pushed deadW to its 320 cap, many after dead taps / misread ropes / ads)
        val faultAge = System.currentTimeMillis() - BotLog.lastFaultAt
        val before = lessons.summary()
        if (faultAge < 20_000) lb.append("lessons: NOT learning from this loss — bot fault ${faultAge / 1000}s before it (${BotLog.lastFault})\n")
        else lessons.onLoss(dead, lb)
        lostThisLevel = true
        BotLog.add(lb.toString())
        // v2.32 (user 12/07: "每關學習到的資訊及其後續影響"): what was learned, in one line
        BotLog.event("LEARN", "from" to "loss", "level" to (levelKey ?: "-"), "deadInHolder" to dead,
            "levelRule" to (lb.lines().firstOrNull { it.startsWith("learn: next time") }?.removePrefix("learn: ") ?: "none"),
            "lessons" to (if (faultAge < 20_000) "not changed (bot fault: ${BotLog.lastFault})" else "$before -> ${lessons.summary()}"),
            "memory" to mem.summary(), "effect" to "next attempt: same position -> the avoided move is skipped; weights apply to every level")
    }

    /**
     * v1.61: one video per attempt (won kept, lost dropped — user's rule). v2.32: that is the timelapse now, see endAttempt().
     */
    fun stop(why: String) {
        running = false
        keepScreenOn(false); livesWaitUntil = 0L
        endAttempt(if (observe) "USER_STOP" else "STOP", LapseEvent.STOP, true, why)
        if (observe) BotLog.add("=== OBSERVE STOP: your launches $obsMoves, same as the bot's choice $obsSame")
        observe = false
        BotLog.add("=== STOP: $why")
        ov.setRemaining(null)
        val userWanted = why == "已暫停" || why == "觀察結束" || why == "已停止"
        status(why, attention = !userWanted)
    }

    /** 📤 — pack log + recent frames + current screen and open the share sheet. */
    fun shareLog() {
        status("打包記錄中…")
        Thread {
            try {
                val f = BotLog.export(this, CaptureService.instance?.grab())
                ui.post { BotLog.share(this, f); status("已存到下載：${f.name}") }
            } catch (e: Throwable) { status("打包失敗：$e") }
        }.start()
    }

    /** (vibration removed at the user's request) */
    private fun alert() {}

    // ------------------------------------------------------------------ main loop
    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val t0 = System.currentTimeMillis()
            val delay = try { (if (observe) observeStep() else step()).also { errStreak = 0 } } catch (e: Throwable) {
                errStreak++
                BotLog.e("step error #$errStreak on ${lastScreen} (recovery: retry in 0.8 s${if (errStreak >= 2 && lastScreen == Screen.CLAW) ", closing the Claw view" else ""})", e)
                status("內部錯誤（$errStreak）：${e.javaClass.simpleName} — 已記錄，嘗試繼續")
                // don't stay stuck on the Claw view if processing it keeps failing: close it
                if (errStreak >= 2 && lastScreen == Screen.CLAW) try { tap(analyzer.X(980), analyzer.Y(1120)) } catch (_: Throwable) {}
                800L
            }
            val t1 = System.currentTimeMillis()
            BotLog.perf.add("step", t1 - t0)
            try { perfTick(t1) } catch (_: Throwable) {}
            if (running) bg.postDelayed(this, delay)
        }
    }

    private fun prefs() = getSharedPreferences("cfg", 0)

    /** v2.17 (user 12/02: "restarting forever is fine"): restarts are unlimited unless the user turns that off */
    private fun canRestart(): Boolean {
        val p = prefs()
        return p.getBoolean("restartForever", true) || restartsThisLevel < p.getInt("maxRestarts", 10).coerceIn(0, 20)
    }

    /** v2.17: out of lives and no ad -> wait on the home menu, look again every N minutes (user: about 20) */
    private var livesWaitUntil = 0L
    private fun livesCheckMs() = prefs().getInt("livesCheckMin", 20).coerceIn(1, 120) * 60_000L
    private fun startLivesWait(why: String) {
        livesWaitUntil = now0() + livesCheckMs()
        BotLog.add("=== OUT OF LIVES: $why -> wait ${livesCheckMs() / 60_000} min, then look at the home menu again")
        livesWaitStatus()
    }
    private fun livesWaitStatus() {
        val left = ((livesWaitUntil - now0()) / 60_000).coerceAtLeast(0) + 1
        status("沒有命：等愛心回復，約 $left 分鐘後再看主畫面")
    }
    /** while waiting: the screen stays on (no taps for 20 min would let it sleep and the game would pause) */
    private fun keepScreenOn(on: Boolean) { if (::ov.isInitialized) ov.keepScreenOn(on) }
    private fun now0() = System.currentTimeMillis()

    private fun step(): Long {
        val t0 = System.currentTimeMillis()
        steps++
        val cap = CaptureService.instance ?: run { stop("螢幕擷取已停止"); return 0 }
        val img = cap.grab() ?: return 200
        // v2.32 (BUG: only observeStep() set it, so every pause-to-think "froze the game 0 ms after the tap")
        frameGrabMs = System.currentTimeMillis()
        curFrame = BotLog.feed(img)
        val p = prefs()
        // ---- v1.63: ads (before everything else: an ad frame must never reach the game logic)
        if (p.getBoolean("adClose", true)) {
            val tNow = System.currentTimeMillis()
            var ctx = ads.context(tNow)
            if (ctx == AdCloser.Ctx.AD) {
                // the activity events are the main evidence; if the picture clearly is one of the game's own screens,
                // the event stream missed something: believe the picture
                analyzer.boardFrozen = true
                val a0 = try { analyzer.analyze(img) } finally { analyzer.boardFrozen = false }
                if (a0.screen in setOf(Screen.GAME, Screen.OUT_OF_SPACE, Screen.PAUSE, Screen.LEVEL_START, Screen.WIN, Screen.MENU, Screen.CLAW, Screen.QUIT_CONFIRM)) {
                    // v1.72: an ad SDK activity in front can play a video of THIS game (log 135414, Vungle): then the
                    // picture proves nothing. Only believe it when the window holds no ad surface.
                    // v1.99 (review): the v1.93 "text on top of the game's own window" check (fgCls = GGISplash) and an unknown
                    // ad activity inside the game package were overruled here by any game-looking picture (surface was forced to
                    // false for non-SDK classes). Always ask the window; only the game's own window may count "unreadable" as no ad.
                    val sdkAd = AdCloser.AD_CLASS.containsMatchIn(ads.fgCls)
                    val surface = ads.adSurfaceShowing().let { s -> if (s == null && !sdkAd && ads.fgCls == ads.gameCls) false else s }
                    if (surface == false) {
                        if (tNow - lastAdDoubt > 5000) { lastAdDoubt = tNow; BotLog.add("AD? foreground says ${ads.fgPkg}/${ads.fgCls} but the screen is ${a0.screen} and no ad view is on screen – treating it as the game") }
                        ctx = AdCloser.Ctx.NONE
                    } else if (tNow - lastAdDoubt > 5000) {
                        lastAdDoubt = tNow
                        BotLog.add("AD: ${ads.fgCls} looks like ${a0.screen} but ${if (surface == null) "its window can't be read" else "an ad view is on screen"} – still an ad (game-like video), NOT tapping the game")
                    }
                }
            }
            if (ctx != AdCloser.Ctx.NONE) {
                lapse.gap(); ov.setRemaining(null)
                // v1.76 (log 150650): the interstitial after "Out of Space -> X" ran 13 s / 19 s and the 15 s restart
                // timeout fired the moment the game came back. Time spent in an ad / the store does not count.
                if (restartPhase > 0) restartAt = tNow
                // v1.88: an ad that interrupts a level is the revive ad even when the bot didn't start it: treat it as
                // rewarded (no early skip / BACK that would lose the revive)
                // (v1.98: not during our own restart flow: the ad after Out of Space -> X is an interstitial)
                ads.rewarded = revivePending || claimX2Pending || lifeAdPending || (restartPhase == 0 && (lastScreen == Screen.GAME || lastScreen == Screen.OUT_OF_SPACE))
                val d = ads.step(ctx, img, tNow) { x, y -> tap(x, y) }
                if (d < 0) { stop(ads.lastNote); return 0 }
                status(ads.lastNote)
                return d
            } else if (ads.inEpisode()) {
                // v1.88: remember what was on screen before the ad (mid-level ad = a revive, even if the bot didn't start it)
                // v2.05b (log 083857 08:27:38): ads that end during our restart flow are interstitials, never a revive (the
                // Restart tap came right after them and the next game frame was taken as "revived")
                adEndedAt = if (restartPhase > 0) 0L else tNow; screenBeforeAd = lastScreen
                if (lifeAdPending) { lifeAdPending = false; lifeAdWatched = true; BotLog.add("life ad over") }
                ads.endEpisode("game in front: ${ads.fgCls.substringAfterLast('.')}")
            }
        }
        if (lastPkg.contains("launcher", true)) { status("不在遊戲畫面（$lastPkg）"); return 1000 }
        // v1.88 (log 160828): after BACK out of the Play Store the Camera app came to the front, and the bot read it as a
        // dim/tutorial screen and tapped it. Another app in front (not the game, not an ad, not the store) -> never tap.
        if (ads.fgPkg.isNotEmpty() && ads.fgPkg != GAME_PKG && ads.fgPkg != ads.gamePkg) {
            if (System.currentTimeMillis() - lastOtherLog > 5000) { lastOtherLog = System.currentTimeMillis(); BotLog.add("another app in front (${ads.fgPkg}) -> not tapping") }
            lapse.gap(); ov.setRemaining(null); status("遊戲不在前景（${ads.fgPkg.substringAfterLast('.')}），請切回遊戲"); return 1000
        }
        // v2.32 timelapse: a screenshot every capture interval while the level is on screen (also between quick reflexes)
        lapseShot(img, System.currentTimeMillis())
        planner.lapMs = p.getInt("lapMs", 9000).toLong()
        // v1.92 (user 12/01): always read the revive row (small jellies above the holder) — a bot started in the middle of a
        // level, or a revive it didn't see, must still know they are there
        analyzer.scanRevive = true
        val settle = p.getInt("settleMs", 350).toLong()
        // ---- fast reflex (belt parking): a jelly landing in the holder is sent straight back out, before any full
        // analysis (~100-200 ms) or planning. Only on the plain game screen, never during our own flows.
        // (never while the Claw view may be opening or closing: a tap there would PICK a jelly and use the booster)
        if (p.getBoolean("beltParking", true) && lastScreen == Screen.GAME && restartPhase == 0 && thinkFrozen == null &&
            System.currentTimeMillis() - lastClawTap > 3000 && System.currentTimeMillis() - lastClawClose > 1500 &&
            pendingDecision == null && analyzer.quickIsGame(img)) {
            val occ = analyzer.quickHolder(img)
            val tq = System.currentTimeMillis()
            for (i in 0 until 5) {
                val c = occ[i]; val prev = prevOcc[i]
                when {
                    c == null -> { occSince[i] = 0L; quickTapAt[i] = 0L }
                    prev == null || prev.dist(c) > 80 -> { occSince[i] = tq; quickTapAt[i] = 0L }   // just arrived
                    occSince[i] == 0L -> occSince[i] = tq - 120                                      // seen by the full pass
                }
            }
            prevOcc = occ
            val n = occ.count { it != null }
            // read the belt seat counter right here too (tiny box, cheap): never trust the estimate alone
            val qc = Digits.readCounter(img, analyzer.counterBox()).takeIf { analyzer.counterOk(it) }
            if (qc != null && qc.first in 0..qc.second) {
                val used = qc.second - qc.first
                // the counter lags our own tap by a moment: just after a tap only let it raise the estimate
                beltEst = if (tq - lastQuick > 350) used else maxOf(beltEst, used)
                beltCapEst = qc.second
            }
            // ---- v2.09 SPAM re-send (user 12/02: "holder too slow — tap the one about to go at high frequency, like I do").
            // Log 093511: a red+grey+cyan triplet in the holder was read as a group of 2, then single cyan: each dead tap
            // cost ~0.7 s of checking before the next try, more jellies came back, Out of Space. A tap on any member
            // does nothing until the whole group (and its seats) is ready, then it leaves at once — so under pressure the
            // newest holder jelly is simply tapped every ~100 ms until it is gone (no rope guess, no effect check).
            val soonIn = if (tq - lastGameAnAt < 1200) lastGameAn?.let { planner.incoming(it, 900) } ?: 0 else 0   // stale belt read -> only a full holder counts
            // v2.20 (log 133403 13:33:00–13:33:44): twins in the holder waited for 2 seats 40 s while SPAM kept putting every
            // returning single straight back (holder 3–4) -> never 2 free seats. A holder group that needs more seats than
            // are free reserves them: hold the singles that come back (only a real overflow re-sends) until it fits.
            val groupWait = (0 until 5).filter { occ[it] != null }.map { val g = quickGroup(it, occ); g.size + revivePartners(g, occ) }
                .filter { it in 2..3 && qc != null && it > qc.first }.maxOrNull() ?: 0
            if (groupWait > 0) lastGroupWaitAt = tq
            val reserved = maxOf(planner.seatWaitSeats(tq), groupWait)
            val pressure = SeatReserve.spamPressure(n, soonIn, reserved)
            val seatOk = qc == null || qc.first >= 1
            if (p.getBoolean("spamResend", true) && pressure && seatOk && !lastEndgame && tq >= holdOffUntil) {
                // target: the newest arrival (the jelly a human re-sends); stick to it while it is still there
                val st = spamTarget
                val still = st != null && occ.getOrNull(st.first)?.let { it.dist(st.second) < 80 } == true
                if (still && tq - spamSince >= 1500) { spamGaveUp = st!!.second; spamGaveUpAt = tq; BotLog.add("SPAM slot ${st.first}: still there after 1.5 s (tied / no seats?) - trying another") }
                val keep = still && tq - spamSince < 1500
                val skip = { k: Int -> tq - spamGaveUpAt < 4000 && spamGaveUp?.let { g -> occ[k]!!.dist(g) < 80 } == true }
                // v2.13 (user 12/02: "a twin/triplet in the holder that can't go out -> send a smaller one"): newest first, but a
                // group needing more seats than are free can't leave — take the newest one that fits instead
                val seatsOf = { k: Int -> val g = quickGroup(k, occ); g.size + revivePartners(g, occ) }
                // v2.29 (observe log 220442): the user parks jellies that can't hit anything and keeps cycling the ones that can.
                // Live colours (something of theirs reachable) go first, newest among them; dead ones only when nothing else.
                val live = { k: Int -> planner.exposureOf(occ[k]!!) != 0 }
                val cands = SeatReserve.order((0 until 5).filter { occ[it] != null && !skip(it) }, seatsOf, { occSince[it] }, reserved)
                    .sortedByDescending { if (live(it)) 1 else 0 }
                val fits = if (qc != null) cands.firstOrNull { seatsOf(it) <= qc.first } else null
                val i = if (keep) st!!.first else fits ?: cands.firstOrNull() ?: -1
                if (!keep && fits != null && cands.isNotEmpty() && fits != cands[0]) BotLog.add("SPAM: newest (slot ${cands[0]}) needs ${seatsOf(cands[0])} seats, ${qc?.first} free -> slot $fits (${seatsOf(fits)} seat(s)) instead")
                if (i >= 0 && tq - lastSpam >= 95) {
                    if (!keep) {
                        spamTarget = i to occ[i]!!; spamSince = tq
                        val qsb = StringBuilder(); planner.reflexQuick(quickGroup(i, occ).map { occ[it]!! }, tq, qsb)
                        BotLog.add("SPAM slot $i (holder $n, back within 0.9 s: $soonIn, seats ${qc?.first ?: "?"}${if (reserved > 0) ", $reserved reserved: overflow only" else ""}): tapping until it leaves. $qsb".trimEnd())
                    }
                    lastSpam = tq; lastQuick = tq; quickTapAt[i] = tq; vSlot = -1
                    att?.let { it.spam++ }
                    tap(analyzer.X(Analyzer.HOLDER_X[i]), analyzer.Y(Analyzer.HOLDER_Y))
                    return 60
                }
                if (i >= 0) return 30
            } else if (spamTarget != null) { BotLog.add("SPAM over after ${tq - spamSince} ms"); spamTarget = null }
            // ---- did the last tap actually go out? (slot emptied / changed, or a seat got taken)
            if (vSlot >= 0 && tq - vAt >= 350) {
                val c = occ[vSlot]
                val left = c == null || c.dist(vColor!!) > 80 || (qc != null && vFree >= 0 && qc.first < vFree)
                if (left) { noEffect = 0; qTether[vSlot] = null }
                else {
                    noEffect++
                    // v1.75: remember the dead tap: this slot is TETHERED (a rope we can't see / a partner that needs a
                    // seat too) until the jellies around it change, or once when more seats are free than now
                    val retried = qTether[vSlot]?.let { it.color.dist(vColor!!) < 60 && it.retried } ?: false
                    qTether[vSlot] = QT(vColor!!, qc?.first ?: -1, retried, occSig(occ))
                    val full = qc != null && qc.first == 0
                    if (full) beltEst = beltCapEst
                    // repeated dead taps: stop hammering, let the full pass look again
                    if (noEffect >= 2) holdOffUntil = tq + (if (full) 600L else 1200L)
                    att?.let { it.noEffect++ }
                    BotLog.add("TAP NO EFFECT slot $vSlot (#$noEffect)${if (full) " – belt full (0/${qc!!.second})" else if (qc == null) " – counter unreadable" else " – counter ${qc.first}/${qc.second}"}")
                }
                vSlot = -1
            }
            val beltFull = (qc != null && qc.first == 0) || beltEst >= beltCapEst
            // a jelly that is still sliding into its slot ignores taps: wait until it has sat there ~120 ms;
            // if a tap didn't take (still there 400 ms later), tap again
            val ready = (0 until 5).filter { i -> occ[i] != null && tq - occSince[i] >= 120 && (quickTapAt[i] == 0L || tq - quickTapAt[i] > 400) && !tethered(i, occ, qc) }
            // like a human: a jelly that comes back while its colour is still showing on the board is fired again at
            // once (keeps the belt busy with useful shots); others only when the holder is getting full
            val usb = StringBuilder()
            // v1.76 SEAT WAIT: the planner keeps seats free for a key group -> no on-sight re-sends; only a full holder
            // (anything coming back would overflow) is relieved, by the group that needs the fewest seats
            val seatWait = planner.seatWaitSeats(tq)
            // v2.20: a twin/triplet waiting for seats -> no on-sight re-sends of singles either (they keep its seats busy)
            val twinFits = if (tq - lastGroupWaitAt < 3000 && qc != null) ready.filter { val g = quickGroup(it, occ); g.size in 2..3 && g.size + revivePartners(g, occ) <= qc.first }.maxByOrNull { occSince[it] } else null
            val useful = if (seatWait > 0 || groupWait > 0) emptyList() else ready.filter { i -> tq - occSince[i] < 1500 && groupUseful(quickGroup(i, occ), occ, usb) }
            // the belt counter is only read by the full pass: keep an estimate (arrivals free a seat, our taps take one)
            beltEst = (beltEst - (0 until 5).count { occ[it] != null && occSince[it] == tq }).coerceAtLeast(0)
            if (ready.isNotEmpty() && (n >= (if (seatWait > 0 || desperate || (groupWait > 0 && twinFits == null)) 5 else reflexAt) || useful.isNotEmpty()) && tq - lastQuick > 150 && !lastEndgame && !beltFull && tq >= holdOffUntil && vSlot < 0) {
                val i = if (twinFits != null) twinFits.also { BotLog.add("seat reservation: the waiting group in slot $it fits now (${qc?.first} free) -> sending it") }
                    else if (seatWait > 0 || groupWait > 0) ready.minWith(compareBy<Int>({ quickGroup(it, occ).size }, { -occSince[it] }))
                    else (useful.ifEmpty { ready }).maxBy { occSince[it] }               // the newest arrival
                val retry = quickTapAt[i] != 0L
                // a linked group (rope seen by the last full analysis) leaves together; arrival timing alone is NOT
                // evidence of a rope (returns come in bursts)
                // v1.60: the holder compacts when a jelly leaves, so the last analysis' slot numbers can be stale:
                // a partner only counts if the same colour still sits in that slot (quickGroup)
                val group = quickGroup(i, occ)
                // v1.75: partners waiting in the revive row leave with it and need seats too
                val seatsNeeded = group.size + revivePartners(group, occ)
                // v1.60: a rope group leaves together and needs a seat for EVERY member: with fewer free seats the
                // tap only tugs at the rope and nothing leaves (log 100228: group of 2 with 1 seat free)
                // v2.07 (log 090407 09:01:09): a "group of 4" in the holder (black+grey+red+grey) — the game has twins and
                // triplets only, so a rope was misread; re-sending it tied up 4 seats for nothing. Never send a group > 3.
                if (group.size > 3) {
                    if (tq - lastRopeWaitLog > 1500) { lastRopeWaitLog = tq; BotLog.add("holder group slots $group has ${group.size} jellies: a rope is misread (max 3) - not re-sending it") }
                } else if (seatsNeeded > 1 && qc != null && qc.first < seatsNeeded) {
                    // v2.13: don't just wait — a smaller ready group that fits the free seats goes instead (the holder must not fill up)
                    val alt = ready.filter { it !in group }.map { it to quickGroup(it, occ) }.filter { (_, g) -> g.size + revivePartners(g, occ) <= qc.first && g.size <= 3 }
                        .maxByOrNull { (k, _) -> occSince[k] }
                    if (alt != null && n >= reflexAt) {
                        val (k, g2) = alt
                        BotLog.add("rope group slots $group needs $seatsNeeded seats, only ${qc.first} free -> re-sending the smaller group slots $g2 instead")
                        val qsb = StringBuilder(); planner.reflexQuick(g2.map { occ[it]!! }, tq, qsb)
                        lastQuick = tq; for (g in g2) quickTapAt[g] = tq
                        vSlot = k; vColor = occ[k]; vAt = tq; vFree = qc.first
                        beltEst += g2.size
                        tap(analyzer.X(Analyzer.HOLDER_X[k]), analyzer.Y(Analyzer.HOLDER_Y))
                        return 100
                    }
                    if (tq - lastRopeWaitLog > 1500) { lastRopeWaitLog = tq; BotLog.add("rope group slots $group${if (seatsNeeded > group.size) " (+${seatsNeeded - group.size} in the revive row)" else ""} needs $seatsNeeded seats, only ${qc.first} free - waiting") }
                } else {
                val qsb = StringBuilder(); if (!retry) planner.reflexQuick(group.map { occ[it]!! }, tq, qsb)
                lastQuick = tq; for (g in group) quickTapAt[g] = tq
                if (!retry) { val am = quickAmmo(group, occ); if (am.none { it == null }) quickSent[group.map { qkey(occ[it]!!) }.sorted().joinToString("+")] = am to (lastGameAn?.board?.total ?: 0) }
                vSlot = i; vColor = occ[i]; vAt = tq; vFree = qc?.first ?: -1
                if (!retry) beltEst += group.size
                att?.let { it.quick++ }
                BotLog.add("QUICK REFLEX slot $i${if (group.size > 1) " (group of ${group.size}: slots $group)" else ""} (holder $n)${if (retry) " RETRY (last tap didn't take)" else ""}: $qsb")
                // a cancelled tap says nothing about the belt: don't count it as a dead tap (the 400 ms retry stays)
                if (!tap(analyzer.X(Analyzer.HOLDER_X[i]), analyzer.Y(Analyzer.HOLDER_Y))) { vSlot = -1; if (!retry) beltEst = (beltEst - group.size).coerceAtLeast(0) }
                return 100
                }
            } else if (usb.isNotEmpty() && tq - lastRopeWaitLog > 1500) { lastRopeWaitLog = tq; BotLog.add(usb.toString().trimEnd()) }
        }
        val an = analyzer.analyze(img)
        lastScreen = an.screen
        // v2.30 (user 12/03: "the 1.x s is a wrong measurement"): right. After the pause/Claw tap the bot slept 1.2 s before
        // it looked again, so the measured freeze time could never be shorter than that (852–1341 ms in log 005228).
        // Now it looks every ~80 ms and does nothing else until the frozen view shows (or 3 s pass).
        if (thinkFrozen != null && an.screen == Screen.GAME && System.currentTimeMillis() - thinkTapAt < 3000) return 80
        if (an.screen == Screen.GAME) { lifeAdTries = 0; lifeAdWatched = false; livesWaitUntil = 0L; quitConfirmTries = 0 }
        if (an.screen == Screen.GAME || an.screen == Screen.LEVEL_START || an.screen == Screen.MENU) { winHandled = false; claimX2Tries = 0; claimX2Pending = false }
        if (an.screen == Screen.GAME && an.levelTier >= 0) levelTier = an.levelTier
        BotLog.perf.add("analyze", System.currentTimeMillis() - frameGrabMs)
        if (an.screen == Screen.GAME) {
            ads.markGame()
            // v1.88 (log 160828, L44): Out of Space -> an ad the bot didn't start (Play On tapped by hand / missed) ->
            // back in the level with a revive row. revivesThisAttempt stayed 0, so the revive row was never scanned:
            // the bot saw an empty deck and 2 holder jellies, thought "endgame, the game sends the rest", and waited
            // while 5 revive jellies sat there. An ad that interrupted the level and ends in the level = a revive.
            if (!revivePending && restartPhase == 0 && adEndedAt > 0 && now0() - adEndedAt < 8000 &&
                (screenBeforeAd == Screen.GAME || screenBeforeAd == Screen.OUT_OF_SPACE)) {
                BotLog.add("ad ended back in the level (screen before the ad: $screenBeforeAd) -> treating it as a revive")
                revivePending = true; reviveTapAt = adEndedAt
            }
            adEndedAt = 0L
            if (revivePending) {
                // v1.63: back from the revive ad: the game cleared the conveyor (and a holder slot) — forget all
                // in-flight state, keep the level memory (same attempt, same deck)
                revivePending = false; oosAdTries = 0; revivesThisAttempt++
                planner.reset(); pendingDecision = null; thinkFrozen = null; stuckCount = 0
                prevOcc = arrayOfNulls(5); occSince.fill(0L); quickTapAt.fill(0L); qTether.fill(null); vSlot = -1; noEffect = 0; holdOffUntil = 0L; beltEst = 0
                BotLog.saveFrame(this, img, "revived", an.log)
                BotLog.add("=== REVIVED by ad (#$revivesThisAttempt this attempt, ${(now0() - reviveTapAt) / 1000}s) – continuing")
                att?.let { it.revives++ }
                lapse.card(LapseEvent.REVIVE)
                status("看廣告復活成功，繼續")
            }
        }
        val tA = System.currentTimeMillis()
        val now = tA
        if (an.screen != Screen.UNKNOWN) unknownSince = 0
        if (an.screen != Screen.CLAW) { clawCloseTries = 0; clawCancelTries = 0; clawPrev = null; clawScrolls = 0; clawSeenAt = 0L; clawFirstGrab = 0L }
        if (an.screen != Screen.POPUP) popupTries = 0
        // v1.61: video only of the level itself; v2.32: the timelapse shoots plain game frames only (gap() elsewhere)
        screenChanged(an.screen)
        guard.observe(an, now)
        if (insertPending && an.screen == Screen.GAME && now - lastInsertAt > 8000) {
            insertPending = false; setInsertMargin(maxOf(0f, insertMargin() - 0.2f))
        }
        // ---- auto-restart sequence (pause → Quit → Quit → Restart)
        if (restartPhase > 0) {
            // v2.17 (user: keep going): a restart flow that times out is dropped, not a stop; the main loop takes over
            if (now - restartAt > 15000) { restartPhase = 0; BotLog.add("=== restart flow timed out on ${an.screen} -> drop it and go on"); status("重開流程逾時 → 繼續"); return 600 }
            when (an.screen) {
                Screen.PAUSE -> an.tap2?.let { BotLog.add("restart: pause menu -> Quit $it"); tap(it.first, it.second); restartPhase = 2; return 1200 }
                Screen.QUIT_CONFIRM -> an.tap2?.let { BotLog.add("restart: confirm -> Quit $it"); tap(it.first, it.second); restartPhase = 3; restartAt = now; return 1500 }
                Screen.OUT_OF_SPACE -> an.tap2?.let { BotLog.add("restart: out of space -> X $it"); tap(it.first, it.second); restartPhase = 2; return 1500 }
                Screen.LEVEL_START -> an.tap?.let {
                    BotLog.add("restart: Restart $it"); tap(it.first, it.second); restartPhase = 0; adEndedAt = 0L
                    planner.reset(); analyzer.resetGrid(); Ocr.reset(); lastTotal = -1; levelKey = null; peekedLevel = null
                    revivePending = false; oosAdTries = 0; revivesThisAttempt = 0
                    status("已重開（第 $restartsThisLevel 次）"); return 2000
                }
                Screen.MENU -> {
                    // quitting can land on the home menu: just play the level again (costs the same heart as a restart)
                    if (an.lives == 0) { restartPhase = 0; if (livesWaitUntil == 0L) startLivesWait("home menu shows 0 lives"); return 60_000 }
                    an.tap?.let { BotLog.add("restart: home menu -> Play $it"); tap(it.first, it.second); restartAt = now; return 2500 }
                }
                // v2.01 (user 12/02): with 0 lives the restart shows the "Jelly Journey" offer (close X top right) and then
                // Out of lives (Watch +1). Any other popup in the way: close it.
                Screen.POPUP -> return popupStep(an, now)
                Screen.GAME -> if (restartPhase == 1 && now - restartAt > 2500) { tap(analyzer.X(975), analyzer.Y(160)); restartAt = now - 1000 }
                else -> {}
            }
            return 600
        }
        when (an.screen) {
            Screen.WIN -> {
                // v1.89: the WIN screen stays up while we tap (and comes back after the x2 ad): book the win once
                if (!winHandled) {
                    winHandled = true
                    levelsDone++
                    endAttempt("WIN", LapseEvent.WIN, true)
                    BotLog.saveFrame(this, img, "win", an.log)
                    planner.reset(); stuckCount = 0; analyzer.resetGrid(); Ocr.reset(); lastTotal = -1
                    levelKey = null; mem.clear(); restartsThisLevel = 0; peekedLevel = null
                    revivePending = false; oosAdTries = 0; revivesThisAttempt = 0
                    val before = lessons.summary()
                    val lb = StringBuilder(); lessons.onWin(!lostThisLevel, lb); BotLog.add(lb.toString())
                    BotLog.event("LEARN", "from" to "win", "firstTry" to !lostThisLevel, "lessons" to "$before -> ${lessons.summary()}",
                        "effect" to "level memory of this level cleared (not needed again); weights carry over to the next level")
                    lostThisLevel = false
                }
                // v1.89 (user 12/01): always take "Claim x2" (an ad for double coins -> the Claw booster sooner).
                // After the ad the screen shows a single green "Continue" (no blue button) -> tapped below.
                val x2 = an.tap2
                if (x2 != null && claimX2Tries < 2 && p.getBoolean("claimX2", true)) {
                    claimX2Tries++; claimX2Pending = true
                    BotLog.add("WIN -> Claim x2 (watch an ad) tap $x2, try $claimX2Tries  (levels this run: $levelsDone)")
                    tap(x2.first, x2.second)
                    status("過關 ×$levelsDone：領兩倍金幣（看廣告）")
                    return 2500
                }
                BotLog.add("WIN -> tap ${an.tap}${if (claimX2Pending) " (after the x2 ad)" else ""}  (levels this run: $levelsDone)")
                claimX2Pending = false
                an.tap?.let { tap(it.first, it.second) }
                status("過關 ×$levelsDone")
                return 1500
            }
            Screen.MENU -> {
                endAttempt("ABANDONED", null, true, "home menu")
                val lives = an.lives
                // v2.17: waiting for lives -> look again only every livesCheckMin minutes (user: ~20 min)
                if (livesWaitUntil != 0L && now0() < livesWaitUntil) { livesWaitStatus(); return minOf(60_000L, livesWaitUntil - now0() + 500) }
                if (livesWaitUntil != 0L) {
                    BotLog.add("lives check after waiting: home menu shows lives=${lives ?: "?"}")
                    livesWaitUntil = 0L; lifeAdTries = 0; lastLifeAdTap = 0L     // a new round: ads may be available again
                }
                if (lives == 0) { startLivesWait("home menu shows 0 lives"); return 60_000 }
                BotLog.add("home menu (lives=${lives ?: "?"}) -> Play ${an.tap}")
                planner.reset(); analyzer.resetGrid(); Ocr.reset(); lastTotal = -1; levelKey = null; peekedLevel = null
                an.tap?.let { tap(it.first, it.second) }
                status("主選單 → Play（命 ${lives ?: "?"}）")
                return 2500
            }
            Screen.POPUP -> {
                // unknown popup: close it with its red X (never tap unknown green buttons)
                if (an.lives == 0) return popupStep(an, now)
                popupTries++
                BotLog.saveFrame(this, img, "popup", an.log)
                if (popupTries > 4) { status("彈窗關不掉：請手動關掉，關掉後會自動繼續"); if (popupTries > 6) popupTries = 0; return 3000 }
                BotLog.add("popup -> close X ${an.tap2}")
                an.tap2?.let { tap(it.first, it.second) }
                status("關閉彈窗")
                return 1500
            }
            Screen.CLAW -> {
                // the Claw view shows the whole deck: remember it, then close without using the booster
                // v2.32 (log 20261207, L18): read 313 ms after the tap, the view was still opening: every colour came out darker
                // and no number was readable (the yellow 20 read as an "orange"), a phantom rope was traced, and all of it went
                // into the level memory. Wait until it has settled; the game is frozen behind it, so waiting costs no game time.
                // After 2.5 s it is read anyway, but then only to fill rows we knew nothing about (absorbClaw clean=false).
                if (clawSeenAt == 0L) { clawSeenAt = now; clawFirstGrab = frameGrabMs }
                val clawWaited = now - clawSeenAt
                if (!an.clawSettled && clawWaited < 2500) {
                    if (clawWaited == 0L) BotLog.add("CLAW view not settled yet (${an.log.lines().firstOrNull { it.startsWith("claw view settled") } ?: "?"}) -> waiting for it")
                    return 90
                }
                val clawClean = an.clawSettled
                val sb0 = StringBuilder()
                if (levelKey == null) { val lv = Ocr.readLevel(img); if (lv != null) { levelKey = "L$lv"; mem.begin(levelKey!!, Analysis(Screen.GAME, null, arrayOfNulls(5), emptyList(), emptyList(), emptyList(), null, ""), sb0) } }
                val prev = clawPrev
                if (prev == null) {
                    clawOffset = 0; mem.absorbClaw(an.clawCols, sb0, 0, an.clawRopes, clawClean)
                } else {
                    // after a drag: by how many rows did the list move? (match colours of the overlap)
                    val sh = clawShift(prev, an.clawCols)
                    sb0.append("claw scroll: shift=$sh rows\n")
                    if (sh > 0) { clawOffset += sh; mem.absorbClaw(an.clawCols, sb0, clawOffset, clean = clawClean) }
                    else clawScrolls = 99          // not scrollable / unreadable -> stop dragging
                }
                clawPrev = an.clawCols
                BotLog.add("CLAW view\n${an.log}$sb0")
                BotLog.event("CLAW", "settled" to clawClean, "waitedMs" to clawWaited, "columns" to an.clawCols.size,
                    "jellies" to an.clawCols.sumOf { it.second.size }, "ropes" to (if (clawClean) an.clawRopes.size else 0),
                    "memColours" to mem.colourTrust(), "why" to (if (thinkFrozen != null) "pause-to-think" else "peek"),
                    lvl = if (clawClean) LogLevel.INFO else LogLevel.WARN)
                BotLog.saveFrame(this, img, "claw", an.log + sb0)
                // try to see deeper rows: drag up exactly 2 rows in the gap between the first two columns
                val xs = an.clawCols.map { it.first }.sorted()
                if (p.getBoolean("clawScroll", false) && clawScrolls < 6 && xs.size >= 2 && an.clawCols.all { it.second.size >= 4 }) {
                    clawScrolls++
                    val gx = (xs[0] + xs[1]) / 2
                    drag(gx, analyzer.Y(2150), analyzer.Y(2150) - analyzer.Y(1925) + analyzer.Y(1545), 900)
                    status("偷看牌堆：往下捲 $clawScrolls")
                    return 900
                }
                thinkWhilePaused("the Claw view", clawFirstGrab)
                // the close animation takes a moment: don't tap X again right away (the tap would land on the game)
                if (now - lastClawClose < 1000) return 300
                lastClawClose = now
                // only taps that really went through count: when the system cancels our gestures the X was never
                // pressed (log 091402 stopped here after 4 cancelled taps). Cancelled ones get a larger budget.
                if (clawCloseTries > 3 || clawCancelTries > 15) {
                    alert(); stop(if (clawCloseTries > 3) "夾子畫面關不掉（可能是教學要求選一隻），請手動處理" else "點擊一直被系統取消，關不掉夾子：請手動按 X，並確認沒有手指碰螢幕")
                    clawCloseTries = 0; clawCancelTries = 0; return 0
                }
                val closed = an.tap2?.let { tap(it.first, it.second) }
                if (closed == true) lapseQuiet(900)       // skip the Claw view closing
                if (closed == true) clawCloseTries++ else if (closed == false) clawCancelTries++
                status("已偷看牌堆：${an.clawCols.sumOf { it.second.size }} 隻、${an.clawRopes.size} 條繩子 → 關閉夾子")
                return 1200
            }
            Screen.PAUSE -> {
                // v1.58: our own pause-to-think (no Claw left): the game is frozen behind the menu, think now
                if (thinkFrozen != null && thinkByPause) { thinkWhilePaused("the pause menu"); thinkByPause = false }
                // paused by accident (or by us, done thinking) while the bot runs: Continue (green)
                BotLog.add("pause menu -> Continue ${an.tap}")
                an.tap?.let { tap(it.first, it.second) }
                lapseQuiet(800)                           // skip the menu fading out
                return 1000
            }
            Screen.LEVEL_START -> {
                // v2.17: waiting for lives -> don't press Play/Restart (it only brings Out of lives back)
                if (livesWaitUntil != 0L && now0() < livesWaitUntil) { livesWaitStatus(); return minOf(60_000L, livesWaitUntil - now0() + 500) }
                if (livesWaitUntil != 0L) { BotLog.add("lives check after waiting: level start screen -> try Play"); livesWaitUntil = 0L; lifeAdTries = 0; lastLifeAdTap = 0L }
                endAttempt("ABANDONED", null, true, "level start screen")    // an attempt that ended without WIN / Out of Space (e.g. quit by hand)
                quickSent.clear(); revivePending = false; oosAdTries = 0; revivesThisAttempt = 0
                BotLog.add("level start screen -> green button ${an.tap}")
                BotLog.saveFrame(this, img, "start", an.log)
                an.tap?.let { tap(it.first, it.second) }
                planner.reset(); analyzer.resetGrid(); Ocr.reset(); lastTotal = -1; levelKey = null; peekedLevel = null
                return 2000
            }
            Screen.OUT_OF_SPACE -> {
                if (insertPending && now - lastInsertAt < 8000) {
                    insertPending = false; setInsertMargin(minOf(3f, insertMargin() + 1f))
                    BotLog.add("insertion learning: Out of Space ${(now - lastInsertAt) / 1000}s after an insertion -> margin %.1f".format(insertMargin()))
                }
                BotLog.saveFrame(this, img, "outofspace", an.log)
                // v1.63 (user 11/30): the yellow "Play On ▶" = watch an ad to revive, no coins, no purchase: allowed.
                // The green coin button and the Fail Offer below are never touched.
                if (revivePending && now - reviveTapAt < 4000) return 800      // our tap is still being answered
                // v1.90 (user 12/01): ad revives only on Hard / Super Hard levels that already failed twice (3rd try on)
                val tierOk = levelTier >= 1 && mem.attempt >= p.getInt("reviveFromAttempt", 3)
                if (!tierOk && an.tap != null) BotLog.add("OUT OF SPACE: no ad revive (level tier $levelTier, attempt ${mem.attempt}: only Hard/Super Hard from try ${p.getInt("reviveFromAttempt", 3)})")
                if (tierOk && p.getBoolean("adRevive", true) && an.tap != null && oosAdTries < 2 && revivesThisAttempt < p.getInt("maxAdRevives", 5)) {
                    oosAdTries++; revivePending = true; reviveTapAt = now
                    BotLog.add("=== OUT OF SPACE -> yellow Play On (watch ad) ${an.tap} try $oosAdTries (revives this attempt: $revivesThisAttempt)")
                    tap(an.tap.first, an.tap.second)
                    status("失敗 → 看廣告復活（不花金幣）")
                    return 2500
                }
                if (an.tap != null) BotLog.add("OUT OF SPACE: ad revive not used (tries $oosAdTries, revives $revivesThisAttempt, option ${p.getBoolean("adRevive", true)})")
                revivePending = false; oosAdTries = 0
                // lost attempt: its timelapse is dropped unless "keep lost" is on (user's rule for the old videos)
                val auto = p.getBoolean("autoRestart3", true)
                if (auto && canRestart() && an.tap2 != null) {
                    restartsThisLevel++
                    BotLog.add("=== OUT OF SPACE -> close (X) and restart #$restartsThisLevel")
                    learnLoss(lastGameAn ?: an)
                    endAttempt("OOS", LapseEvent.LOSS, lapse.settings.keepLost, "restart #$restartsThisLevel")
                    tap(an.tap2.first, an.tap2.second); restartPhase = 2; restartAt = now
                    status("失敗 → 重開 #$restartsThisLevel"); return 1500
                }
                endAttempt("OOS", LapseEvent.LOSS, lapse.settings.keepLost, "no restart: stopped")
                alert(); stop("失敗（Out of Space）— 沒有可用的看廣告復活，金幣 Play On 不會按，請手動處理"); return 0
            }
            Screen.QUIT_CONFIRM -> {
                // v2.31 (user 12/03, running overnight): this dialog shows up when an ad's BACK lands in the game (pause ->
                // quit?). Don't stop: BACK closes it (-> pause menu -> Continue, handled below). If it is still there after
                // 3 BACKs, quit and restart the level instead of waiting for the user (costs a life, the bot keeps going).
                if (quitConfirmTries == 0) BotLog.saveFrame(this, img, "quitconfirm", an.log)
                quitConfirmTries++
                if (quitConfirmTries <= 3) {
                    BotLog.add("quit-confirm dialog (not ours) -> BACK #$quitConfirmTries")
                    performGlobalAction(GLOBAL_ACTION_BACK); status("放棄確認視窗 → 返回（第 $quitConfirmTries 次）"); return 1200
                }
                quitConfirmTries = 0
                if (canRestart() && an.tap2 != null) {
                    restartsThisLevel++
                    BotLog.add("=== quit-confirm still there after 3 BACKs -> Quit and restart #$restartsThisLevel")
                    endAttempt("QUIT", LapseEvent.STOP, true, "quit-confirm dialog")
                    tap(an.tap2.first, an.tap2.second); restartPhase = 3; restartAt = now
                    status("放棄確認關不掉 → 重開 #$restartsThisLevel"); return 1500
                }
                alert(); stop("出現放棄確認視窗，按返回關不掉，請手動處理"); return 0
            }
            Screen.DIM -> {
                // v1.93 (user 12/01, log 173854): never tap a dim / tutorial screen. An OKX ad drawn over the game's own
                // activity was read as "dim" and tapped 12 times (each opened the Play Store); and a new tutorial tapped
                // away by the bot is a rule the user never sees. The user handles these; we wait.
                if (now - lastDimLog > 5000) { lastDimLog = now; BotLog.add("DIM/tutorial screen -> NOT tapping, waiting for the user\n${an.log}"); BotLog.saveFrame(this, img, "dim", an.log) }
                status("教學／對話框：請自己處理（bot 不點）", attention = true)
                return 1000
            }
            Screen.UNKNOWN -> {
                if (unknownSince == 0L) { unknownSince = now; BotLog.saveFrame(this, img, "unknown", an.log); BotLog.add("UNKNOWN screen (foreground ${ads.fgPkg} / ${ads.fgCls})\n${an.log}") }
                val secs = (now - unknownSince) / 1000
                // ads and other unknown screens: the user closes them; just wait and carry on when the game is back
                status("未知畫面／廣告 ${secs}s：請手動關掉，關掉後會自動繼續", attention = secs >= 10)
                return 1000
            }
            Screen.GAME -> {}
        }
        val b = an.board
        if (b == null || b.total == 0) { status("等待盤面…"); return 300 }
        lastGameAn = an; lastGameAnAt = now
        ov.setRemaining(b.total)                  // v2.32: fixed counter, top-right (only a changed number is redrawn)
        att?.let { it.lastCubes = b.total }
        checkDiff(an, now)
        prevOcc = analyzer.quickHolder(img)
        if (an.beltFromCounter) { beltEst = an.beltCount; beltCapEst = an.beltCap }
        // colours that just went round and hit nothing are NOT re-fired on sight (that was the "empty riding" loop)
        exposedColors = Sim.exposed(b, b.cells, b.clusters.size).let { ex -> exposedCount = ex; b.clusters.filterIndexed { i, c -> ex[i] > 0 && !planner.isNoHit(c) } }
        if (thinkFrozen != null && now - thinkStart > 6000) { BotLog.add("pause-to-think: the game never paused"); thinkFrozen = null; thinkByPause = false }
        pendingDecision?.let { pd ->
            pendingDecision = null
            val paused = now - thinkStart
            // the game kept running for a moment before the Claw view paused it, so jellies may have arrived or
            // vanished meanwhile. The thought move still holds if the jelly is where it was and no new units appeared.
            val fz = pendingFrozen
            val pj = pd.jelly
            val stillThere = pj != null && (if (pj.inHolder) an.holder.getOrNull(pj.index)?.color?.dist(pj.color)?.let { it < 60 } == true
                else an.deck.any { kotlin.math.abs(it.x - pj.x) < 60 && it.color.dist(pj.color) < 60 })
            val unitsNow = an.holder.count { it != null } + an.beltCount
            val unitsThen = fz?.let { it.holder.count { h -> h != null } + it.beltCount } ?: unitsNow
            val fits = unitsNow + (if (pd.willReturn) maxOf(1, pj?.links?.size?.plus(1) ?: 1) else 0) <= planner.capTotal
            if (pj != null && (looseKey(an) == pendingKey || (stillThere && unitsNow <= unitsThen && fits))) {
                planner.shiftTime(paused)
                BotLog.add("PLAY thought move after pause (${paused}ms): $pj : ${pd.reason}"); uselessThinks = 0
                if (deckPullHeld(an, pj, now)) return 150
                mem.record(mem.moveKey(pj), planner.lastAltKeys, planner.lastMargin, planner.lastBestScore)
                logDecision(an, pj, pd.reason, "pause-to-think", 0, 0)
                if (!tap(pd.tapX, pd.tapY)) { planner.lastTapCancelled = true; mem.dropLast(mem.moveKey(pj)); pendingDiff = null; return 500 }
                if (!pj.inHolder && !pj.revive) { lastInsertAt = now; insertPending = true }
                status("暫停思考後出手：${pj.key}")
                return p.getInt("settleMs", 350).toLong()
            }
            if (pd.jelly != null) planner.undoLast(thinkStart)
            planner.shiftTime(paused)
            BotLog.add("thought move dropped (screen changed or nothing to do): ${pd.reason}"); uselessThinks++
        }
        // ---- belt parking: jellies on the belt don't use holder slots. Keep the holder at ≤ 3 by re-sending
        // whatever comes back at once (fast path, no planning), so up to 8 units can be in play.
        val parking = p.getBoolean("beltParking", true)
        // v1.81: belt parking keeps ≤ 3 in the holder, so units in play = seats + 3 (8 with 5 seats, 9 with the +1 booster)
        // v1.95: in a dead end the holder is used to the last slot (dig mode): seats + 5 units instead of seats + 3
        if (desperate && planner.stalledFor < 5000) { desperate = false; BotLog.add("dig mode over: cubes are being cleared again") }
        planner.capTotal = if (parking) analyzer.seatCap + (if (desperate) 5 else 3) else 5
        val holdN = an.holder.count { it != null }
        val trackLog = StringBuilder(); planner.trackBelt(an, now, trackLog)
        // react BEFORE the holder fills: count what is about to come back (belt positions + measured speed)
        // returns come in bursts (jellies launched one after another ride together) and our reaction takes
        // ~1 s, so act when the holder could reach 4 within the next 2 s
        val soon = planner.incoming(an, 2000)
        // parked jellies take belt slots that productive launches need: park only what the holder can't safely keep
        // v1.76 SEAT WAIT: a holder of 4 with nothing coming back is fine — only park what would overflow, fewest seats first
        val seatWaitN = planner.seatWaitSeats(now)
        // v1.87 (log 153600): during a SEAT WAIT, "holder + coming back within 2 s >= 5" still parked at holder 4 + 1
        // coming (that one lands as the 5th: no overflow) and kept holder 3 / belt 4 -> 1 free seat for a group of 2.
        // Now only park when it would really overflow (6+), or when the holder is already full.
        val parkNow = if (seatWaitN > 0 || desperate) holdN >= 5 || holdN + soon >= 6 else holdN >= 4 || holdN + soon >= 5
        if (parking && parkNow && holdN > 0 && an.beltFromCounter && an.beltCount < an.beltCap && now - lastReflex > 450 &&
            !Planner.isEndgame(an, holdN + an.beltCount)) {
            val sbR = StringBuilder()
            if (seatWaitN > 0) sbR.append("(seat wait: parking only to avoid an overflow)\n")
            val j = planner.reflex(an, now, sbR, fewestSeats = seatWaitN > 0)
            if (j != null) {
                lastReflex = now
                att?.let { it.reflex++ }
                BotLog.add("REFLEX holder=$holdN incoming=$soon belt=${an.beltCount}/${an.beltCap}: $trackLog$sbR")
                // v1.79: a cancelled tap sent nothing: drop the booking, or a phantom "returning" unit blocks plans
                if (!tap(j.x, j.y)) { planner.undoLast(now); BotLog.add("reflex tap cancelled -> booking dropped"); return 250 }
                status("保持 holder 空位：再派 ${j.key}")
                return 250
            }
        }
        // a restart (manual or by the game) refills the board; demand it on 2 frames in a row so a single
        // misread doesn't wipe the planner and the level memory
        val grew = lastTotal >= 0 && b.total > lastTotal + 20 && b.total > lastTotal * 13 / 10
        // v1.70: a real new level / restart passes the WIN or level-start screen (both reset everything already).
        // Log 131755: ONE bad grid (origin jumped into the belt: 33x39, 889 cubes instead of 669) survived two
        // frames because the grid is cached, wiped the planner and started a NEW L28 memory mid-level.
        // Now: first re-measure the grid; reset only if the bigger board is still there 3 s later.
        if (grew) {
            if (growFrames == 0) { growSince = now; analyzer.resetPitch(); BotLog.add("board read ${b.total} > ${lastTotal}: re-measuring the grid") }
            growFrames++
            if (now - growSince < 3000) return 200
            BotLog.add("board grew ${lastTotal}->${b.total} for 3 s: new level / restarted?")
            endAttempt("RESET", null, true, "board grew ${lastTotal}->${b.total}")
            analyzer.resetGrid(); planner.reset(); Ocr.reset(); levelKey = null
        }
        growFrames = 0
        lastTotal = b.total
        // ---- act only on a settled screen. Jellies wobble (idle animation), so position/colour are NOT part
        // of the key: only which slots are occupied, the numbers, the number of deck columns and the belt counter.
        // Two identical reads ≥250 ms apart are enough; after 1.5 s of flicker we go ahead anyway.
        val key = an.holder.joinToString("|") { it?.let { j -> "o${j.ammo}" } ?: "-" } + "#" +
            an.deck.size + ":" + an.deck.joinToString(",") { "${it.ammo}" } + "#" + an.beltCount
        // endgame: deck empty and every remaining jelly fits in the holder -> overflow is impossible.
        // The belt never stops moving then, so don't wait for a settled screen; just keep launching.
        val endgame = Planner.isEndgame(an, an.holder.count { it != null } + an.beltCount)
        lastEndgame = endgame
        if (endgame) {
            // the game itself sends every remaining jelly out in this phase — just watch.
            // Only if nothing has changed for 4 s (game didn't take over) do we launch ourselves.
            val ek = an.holder.joinToString("|") { it?.let { j -> "o${j.ammo}" } ?: "-" } + "#" + an.deck.joinToString(",") { "${it.ammo}" }
            if (ek != endKey) { endKey = ek; endSince = now }
            // the game only takes over once the deck is empty; with jellies still in the deck we play on ourselves
            if (an.deck.isNotEmpty()) endSince = 0L
            if (an.holder.any { it != null } || an.deck.isNotEmpty()) {
                if (an.deck.isEmpty() && now - endSince < 2500) { status("收尾：遊戲自動派出剩下的果凍…"); return 300 }
                if (an.deck.isEmpty()) BotLog.add("endgame: nothing moved for 2.5 s -> launching myself")
            } else { status("收尾：等方塊清完…"); return 400 }
        } else endKey = ""
        if (endgame) waitingSince = 0L
        if (!endgame && waitingSince == 0L) waitingSince = now
        val forced = endgame || now - waitingSince > 600
        if (key != stableKey && !forced) { stableKey = key; stableSince = now; return 80 }
        if (key == stableKey && now - stableSince < 120 && !forced) return 80
        if (forced && key != stableKey) BotLog.add("screen keeps changing — acting anyway")
        stableKey = key; waitingSince = 0L
        val sb = StringBuilder(trackLog)
        if (!an.beltFromCounter) Ocr.readCounter(img, analyzer.counterBox(), sb)?.takeIf { analyzer.counterOk(it) }?.let { (free, capN) ->
            an.beltCount = capN - free; an.beltFromCounter = true; an.beltCap = capN
        }
        // ---- level memory (deck order is the same on every attempt)
        if (levelKey == null) {
            val lv = Ocr.readLevel(img)
            levelKey = if (lv != null) "L$lv" else "B${b.cols}x${b.rows}:${b.counts.sorted().joinToString(",")}"
            mem.begin(levelKey!!, an, sb)
            startAttempt(levelKey!!, an)
        }
        if (planner.advancedColumns.isNotEmpty()) { deckSincePeek += planner.advancedColumns.size; mem.advance(planner.advancedColumns.toList()); planner.advancedColumns.clear() }
        mem.observe(an)
        if (mem.notes.isNotEmpty()) { sb.append(mem.notes); mem.notes.setLength(0) }
        mem.applyLinks(an, sb, planner::isTethered)
        // v1.65: a firework at the front of a column: launch it (one tap, it never takes a holder slot or a seat on
        // the belt as far as we know). It blocks its column until then; what it hits is random, so the planner
        // doesn't count on it.
        // v1.75: the rainbow drop (彩色水滴) is a JOKER (user 11/30: it takes a belt seat, treat it as a wildcard, maybe
        // it can prevent dead ends). It is kept, and thrown (needs a free seat) when the planner finds no safe move
        // or the board stalls (see throwRainbow), when it has blocked its deck column for 15 s with ≥ 2 seats free,
        // or when it sits in the holder while the holder holds ≥ 3.
        val freeSeats = if (an.beltFromCounter) an.beltCap - an.beltCount else 0
        val rbDeck = an.deck.firstOrNull { it.rainbow }
        if (rbDeck == null) rainbowFrontSince = 0L else if (rainbowFrontSince == 0L) rainbowFrontSince = now
        val rbHold = an.holder.firstOrNull { it?.rainbow == true }
        when {
            rbDeck != null && now - rainbowFrontSince > 15_000 && freeSeats >= 2 -> if (throwRainbow(an, "it has blocked its column for ${(now - rainbowFrontSince) / 1000}s")) return 800
            rbHold != null && an.holder.count { it != null } >= 3 && freeSeats >= 1 -> if (throwRainbow(an, "it takes a holder slot and the holder holds ${an.holder.count { it != null }}")) return 800
        }
        an.deck.firstOrNull { it.firework && !it.rainbow }?.let { fw ->
            if (now - lastFireworkTap > 1500 && fireworkTries < 4) {
                fireworkTries = if (fw.x == lastFireworkX && fw.y == lastFireworkY) fireworkTries + 1 else 1
                lastFireworkTap = now; lastFireworkX = fw.x; lastFireworkY = fw.y
                BotLog.add("FIREWORK at ${fw.key} -> launch (try $fireworkTries)")
                if (tap(fw.x, fw.y)) mem.fireworkGone(fw.x)
                status("發射煙火")
                return 800
            }
        } ?: run { if (an.deck.none { it.firework && !it.rainbow }) fireworkTries = 0 }
        // optional: open the Claw to see the whole deck. Peeking costs nothing (we close it without picking),
        // so do it at the start of a level and again whenever the known part of the deck runs out
        // (every 3+ deck launches at most, only while the belt is empty so nothing is missed).
        // v2.25 (user 12/02 17:42: "peek again after a few launches, plan further ahead"): the re-peek needed an EMPTY belt,
        // which mid-level almost never happens (0 re-peeks in all of today's logs). The Claw view pauses the game, so the
        // belt need not be empty: only no return in the next ~1.8 s (the view takes ~1.3 s to open) and room in the holder.
        // Peek when a column's known part ends within 4 jellies; if a peek taught nothing new, wait for more launches.
        val peekEvery = if (peekGain == 0) 5 else 2
        val repeek = peekedLevel == levelKey && deckSincePeek >= peekEvery && (mem.needsPeek(an) || mem.shortSight(an)) &&
            (an.beltCount == 0 || (planner.incoming(an, freezeGuardMs(1800)) == 0 && an.holder.count { it != null } <= 3))
        if (p.getBoolean("peekClaw", true) && levelKey != null && (peekedLevel != levelKey || repeek)) {
            val launchesSince = deckSincePeek
            peekedLevel = levelKey; deckSincePeek = 0
            peekGain = if (!repeek || peekKnownBefore < 0) 1 else mem.knownTotal() - peekKnownBefore
            if (repeek) BotLog.add("peek again: $launchesSince deck launches since the last peek, known part short (last peek added $peekGain)")
            peekKnownBefore = mem.knownTotal()
            if (clawAvailable(img)) {
                BotLog.add("peek: opening the Claw to read the deck")
                // v2.32: this early return used to drop the frame's log — on a level's first frame that is where
                // LevelMemory.begin() says "attempt N, known depth …" (none of L18's 14 attempts had it in log 20261207)
                if (sb.isNotEmpty()) BotLog.add("peek frame (level ${levelKey ?: "?"}):\n${an.log}$sb")
                status("偷看牌堆中（開夾子）…")
                muteRec(); lastClawTap = System.currentTimeMillis(); tap(analyzer.X(428), analyzer.Y(2245)); return 1500
            } else BotLog.add("peek: Claw not available (locked / no free uses) — skipped")
        }
        sb.append("levelmem: ${mem.summary()}\n")
        val tO = System.currentTimeMillis()
        // a hard decision while the belt is moving: pause the game with the Claw view and think there
        // (never right before returns: the Claw view takes ~1.3 s to pause the game and we can't react meanwhile)
        // v2.15 (log 114711: 50 Claw pauses in one session, ~every 5 s while stuck, 3 led to a move; each costs ~1.35 s of
        // blind time before the game freezes): after 3 pauses in a row that gave nothing, no pause-to-think for 30 s
        if (uselessThinks >= 3) { thinkCooldownUntil = now + 30_000; uselessThinks = 0; BotLog.add("pause-to-think: 3 pauses in a row gave nothing -> not pausing for 30 s") }
        if (p.getBoolean("thinkPause", true) && mem.hasLost && an.beltCount > 0 && now - lastThinkPause > 4000 && now >= thinkCooldownUntil &&
            an.holder.count { it != null } <= 2 && planner.incoming(an, freezeGuardMs(2500)) == 0 &&
            thinkFrozen == null && pendingDecision == null && planner.tapSettled(now)) {
            thinkFrozen = an; thinkStart = now; lastThinkPause = now
            // v2.14: the Claw view also refreshes the deck memory, but (old note) takes ~1.3 s to freeze the game; the pause
            // button is used when the memory doesn't need a look — unless the measured times say the Claw is as quick
            val clawMs = p.getLong("pauseMsClaw", 1300L); val btnMs = p.getLong("pauseMsButton", 600L)
            val wantClaw = mem.needsPeek(an) || clawMs <= btnMs + 150
            if (wantClaw && clawAvailable(img)) {
                thinkByPause = false; peekedLevel = levelKey; deckSincePeek = 0
                BotLog.add("pause-to-think: opening the Claw view")
                muteRec(); lastClawTap = System.currentTimeMillis(); thinkTapAt = lastClawTap; tap(analyzer.X(428), analyzer.Y(2245))
                status("暫停（夾子畫面）思考中…")
            } else {
                // no Claw: the game's own pause button freezes everything just as well (user's suggestion)
                thinkByPause = true
                BotLog.add("pause-to-think: pressing the pause button")
                muteRec(); thinkTapAt = System.currentTimeMillis(); tap(analyzer.X(975), analyzer.Y(160))
                status("暫停（暫停鍵）思考中…")
            }
            return 80
        }
        planner.lostBefore = mem.hasLost
        planner.tsimVeto = p.getBoolean("tsimVeto", true)
        // time is only free while the belt is empty (nothing moves): think hard then, think FAST while jellies ride.
        // (A human launches every 1-2 s; a 2-3 s think made the screen change under us and doubled the work.)
        val beltIdle = an.beltCount == 0
        planner.thinkHarder = mem.hasLost && beltIdle && staleCount < 2
        planner.fastMs = if (beltIdle) 0L else 450L
        lessons.apply(planner)
        // the game waits for our first tap: think long about the whole level before it
        val opening = mem.movesThisAttempt == 0 && an.beltCount == 0 && an.holder.all { it == null }
        planner.solveMs = if (opening) 12_000 else if (beltIdle) 1_500 else 300
        if (opening) status(if (mem.hasLost) "開局：算整局中（最多 12 秒，遊戲在等我們）…" else "開局：規劃第一步…")
        BotLog.ctx.nextDecision()
        val d = planner.decide(an, now, sb, mem.future(an), mem.avoidNow(an), mem::moveKey)
        trace(an, now, d?.jelly?.key ?: "wait", d?.reason ?: sb.lines().lastOrNull { it.isNotBlank() } ?: "")
        // v2.12: the learnt group landing gap survives restarts
        if (planner.returnGapMs != savedGap) { savedGap = planner.returnGapMs; p.edit().putLong("returnGapMs", savedGap).apply() }
        if (planner.suspectCells.isNotEmpty()) { analyzer.recheckCells(planner.suspectCells); planner.suspectCells.clear() }   // v2.11
        if (planner.gridSuspect) { planner.gridSuspect = false; analyzer.resetPitch(); lastTotal = -1 }
        if (planner.advancedColumns.isNotEmpty()) { deckSincePeek += planner.advancedColumns.size; mem.advance(planner.advancedColumns.toList()); planner.advancedColumns.clear() }
        val tP = System.currentTimeMillis()
        BotLog.perf.add("plan", tP - tO)
        val timing = "time: analyze=${tA - t0}ms ocr=${tO - tA}ms plan=${tP - tO}ms ocrCalls=${Ocr.calls}\n"
        val full = an.log + sb + timing
        if (d == null && planner.stalledNow && !planner.hiddenDoubtArmed && throwRainbow(an, "the board has been stalled (nothing cleared)")) return 800
        // v1.90 (user 12/01, log 170120): jellies kept circling for a minute and nothing was cleared — a dead end the bot
        // never called. 45 s without a single cleared cube: stop and hand over (never restart on our own judgement).
        // v1.92 (log 171608, L47): the stop came while a triplet (hits 47, opens 6 dead jellies) only waited for 3 seats; the
        // user pressed ▶ and the bot won the level. A move that could still hit but waits for seats/room is not a dead end
        // (stop only after 150 s then).
        val waitingForSeats = planner.blockedHitMax > 0
        if (planner.stalledFor > (if (waitingForSeats) 150_000 else 45_000) && an.beltCount > 0) {
            // v1.95 (user 12/01 18:28: "the holder wasn't full yet"): before calling it a dead end, dig — keep the holder up
            // to 4–5 (park only what would overflow) so belt seats free up, and pull deck jellies even if they hit nothing
            // (new colours / hidden rows may open something). Only a dig mode that clears nothing for 60 s is a dead end.
            if (!desperate) {
                desperate = true; desperateAt = now
                BotLog.add("=== STALLED ${planner.stalledFor / 1000}s: DIG MODE (holder up to 5, capacity seats+5, digging the deck)")
                status("卡住 → 挖牌堆（holder 用到滿）")
            } else if (now - desperateAt > 60_000) {
                // v1.94 (user 12/01 18:15): a dead end -> restart the level (pause -> Quit -> Quit -> Restart), like a loss
                if (canRestart() && p.getBoolean("autoRestart3", true)) {
                    restartsThisLevel++; desperate = false
                    BotLog.add("=== DEAD END: nothing cleared for ${planner.stalledFor / 1000}s (dig mode too) -> restart #$restartsThisLevel")
                    learnLoss(an)
                    endAttempt("DEAD_END", LapseEvent.DEADEND, lapse.settings.keepLost, "restart #$restartsThisLevel")   // a lost attempt
                    restartPhase = 1; restartAt = now - 3000    // phase 1: press the pause button on the next game frame
                    status("死局 → 重開 #$restartsThisLevel"); return 300
                }
                BotLog.add("=== DEAD END: nothing cleared for ${planner.stalledFor / 1000}s, restarts used up -> stop")
                endAttempt("DEAD_END", LapseEvent.DEADEND, lapse.settings.keepLost, "restarts used up")
                stop("死局：${planner.stalledFor / 1000} 秒都沒有消掉方塊，這關已重開 $restartsThisLevel 次，請手動處理"); return 0
            }
        }
        if (d == null) {
            att?.let { it.waits++ }
            status("等待輸送帶 ${an.beltCount}/${an.beltCap} 剩${b.total}")
            BotLog.add("wait belt=${an.beltCount}\n$sb$timing")
            if (now - lastWaitSave > 2500) { lastWaitSave = now; BotLog.saveFrame(this, img, "wait", full) }
            return 150
        }
        // every line the search can see ends in an overflow, 4 decisions in a row: the attempt is lost anyway
        // (same heart either way) -> give up now instead of playing it out, and learn from the moves so far
        // v1.58: NO early restart any more (user: never restart on a guess). The search can be wrong (it was: blue
        // jellies matched to the cyan cubes), so a "doomed" verdict is only logged; we play on.
        if (d.jelly != null && planner.doomedStreak == 4) BotLog.add("note: every line the search sees overflows (doomed streak 4) – playing on, no restart")
        // a long think: the screen may have moved on (a jelly came back, a slot shifted) -> check before tapping
        if (d.jelly != null && tP - t0 > 700) {
            val img2 = cap.grab()
            val an2 = img2?.let { analyzer.analyze(it) }
            // compare WHAT is where, not the numbers: a number we filled in from the belt/prediction is unreadable
            // on a fresh frame, and that must not count as a change (it caused endless replanning)
            val key1 = looseKey(an); val key2 = an2?.let { looseKey(it) }
            if (staleCount < 3 && (an2 == null || an2.screen != Screen.GAME || key2 != key1)) {
                staleCount++; planner.undoLast(now)
                BotLog.add("state changed while planning (${tP - t0}ms): $key1 -> $key2 — replanning")
                return 50
            }
        }
        staleCount = 0
        if (d.jelly == null && throwRainbow(an, "the planner found no safe move (${d.reason})")) { stuckCount = 0; return 800 }
        if (d.jelly == null) {
            stuckCount++
            BotLog.add("${d.reason} #$stuckCount\n$full")
            if (stuckCount == 1) BotLog.saveFrame(this, img, "stuck", full)
            if (stuckCount >= 6 && canRestart() && p.getBoolean("autoRestart3", true)) {
                // v2.16 (user 12/02: keep going unless many dead ends were tried): no safe move 6x -> restart like a dead end
                restartsThisLevel++; stuckCount = 0; desperate = false
                BotLog.add("=== STUCK: no safe move 6x -> restart #$restartsThisLevel")
                learnLoss(an)
                endAttempt("STUCK", LapseEvent.STUCK, lapse.settings.keepLost, "restart #$restartsThisLevel")
                restartPhase = 1; restartAt = now - 3000
                status("找不到好的一步 → 重開 #$restartsThisLevel"); return 300
            }
            if (stuckCount >= 6) {
                // v1.58: never quit the level on our own verdict (it was wrong in log 093448). Hand it to the
                // user instead: the bot stops, nothing is tapped, no heart is spent.
                BotLog.saveFrame(this, img, "stuck", full)
                endAttempt("STUCK", LapseEvent.STUCK, true, "stopped for the user")
                alert(); stop("找不到好的一步（bot 判斷可能有誤，不會自動重開）：請手動走一步後再按 ▶，或按📤傳記錄"); return 0
            }
            status("死局? $stuckCount"); return 400
        }
        stuckCount = 0
        // hard gate: no free seat on the belt (counter 0/N) → the tap would do nothing. Never tap blind.
        if (an.beltFromCounter && an.beltCount >= an.beltCap) {
            planner.undoLast(now)
            status("輸送帶滿 ${an.beltCap}/${an.beltCap}，等空位")
            BotLog.add("belt full by counter – tap of ${d.jelly} held back")
            return 120
        }
        // v1.96 (log 183748, user: "a new jelly inserted at the wrong time"): the frame read the holder as 1 jelly while it
        // really held 4-5 (they were landing / moving), the planner judged a deck pull safe, the pull went out and the
        // holder overflowed. A deck pull (adds a unit) is only made when the holder count agrees with the last reads
        // (the fast holder scan included): never on a sudden drop we didn't cause.
        // v1.99 (review): the same deck-pull guard for every tap path (the thought move after a pause skipped it)
        if (deckPullHeld(an, d.jelly, now)) return 150
        BotLog.add("TAP ${d.jelly} : ${d.reason}\n$full")
        logDecision(an, d.jelly, d.reason, "planner", tA - t0, tP - tO)
        mem.record(mem.moveKey(d.jelly), planner.lastAltKeys, planner.lastMargin, planner.lastBestScore)
        BotLog.saveFrame(this, img, "tap", full)
        val okTap = tap(d.tapX, d.tapY)
        val j = d.jelly
        // v1.99 (review): only a tap that went out counts for the insertion learning
        if (okTap && !j.inHolder && !j.revive) { lastInsertAt = now; insertPending = true }
        if (!okTap) {
            // the system cancelled the tap: it may or may not have reached the game. Don't ban the move, don't
            // count it as made; the effect check on the next frame sorts out which it was.
            planner.lastTapCancelled = true
            mem.dropLast(mem.moveKey(j))
            pendingDiff = null
            BotLog.w("planned tap ${j.key} cancelled by the system (recovery: the next frame checks whether it reached the game)")
            return 500
        }
        status("${if (j.inHolder) "格" else "堆"}${j.index + 1}${if (j.links.isNotEmpty()) "⛓" else ""} 彈${j.ammo ?: "?"} 剩${b.total} (${tP - t0}ms)")
        return settle
    }

    /**
     * v2.01 (user 12/02): a popup during the restart flow or with 0 lives.
     *  - Out of lives: tap the LEFT part of the yellow "Watch +1" (Analyzer checks that spot is yellow, never the green
     *    coin Refill). After one watched ad the popup is closed with its X (the restart then goes on, or shows it again).
     *    At most 3 ads before a level is back on screen; no Watch button -> stop and wait for the user.
     *  - anything else (the "Jelly Journey" offer): close it with its red X.
     */
    private fun popupStep(an: Analysis, now: Long): Long {
        restartAt = now
        if (an.lives == 0) {
            val t = an.lifeAd
            if (lifeAdWatched) {
                lifeAdWatched = false
                an.tap2?.let { BotLog.add("out of lives after the life ad -> close X $it"); tap(it.first, it.second); status("看完廣告，關閉彈窗"); return 1500 }
            }
            if (livesWaitUntil != 0L && now0() >= livesWaitUntil) { livesWaitUntil = 0L; lifeAdTries = 0; lastLifeAdTap = 0L; BotLog.add("lives check after waiting: still the Out of lives popup -> try the ad again") }
            // v2.11 (log 095547): each tap showed a loading spinner and the ad never came (none available right then); the
            // 3 tries were 3 s apart and the bot stopped. Wait while it loads; space tries 12 s apart; up to 5.
            if (an.lifeAdLoading) { status("沒有命：廣告載入中…"); return 1000 }
            if (t != null && prefs().getBoolean("adLife", true) && lifeAdTries < 5 && now0() - lastLifeAdTap < 12_000) {
                status("沒有命：廣告沒載入，${(12_000 - (now0() - lastLifeAdTap)) / 1000} 秒後再試"); return 1000
            }
            if (t != null && prefs().getBoolean("adLife", true) && lifeAdTries < 5) {
                lifeAdTries++; lifeAdPending = true; lastLifeAdTap = now0()
                BotLog.add("OUT OF LIVES -> Watch +1 (ad for a life) tap $t, try $lifeAdTries")
                tap(t.first, t.second)
                status("沒有命：看廣告換 1 顆愛心（第 $lifeAdTries 次）")
                return 3000
            }
            BotLog.add("out of lives: ${an.log.lines().lastOrNull { it.startsWith("popup: OUT OF LIVES") } ?: ""}")
            // v2.17 (user 12/02): never stop here. Close the popup (X) -> home menu, wait ~20 min, look again.
            restartPhase = 0
            if (livesWaitUntil == 0L) startLivesWait(if (t == null) "no Watch +1 button" else "$lifeAdTries ads tried, still 0 lives")
            else livesWaitStatus()
            val x = an.tap2
            if (x != null && now0() - lastLivesCloseX > 5000) { lastLivesCloseX = now0(); BotLog.add("out of lives -> close X $x (go to the home menu and wait)"); tap(x.first, x.second); return 2000 }
            return minOf(60_000L, (livesWaitUntil - now0()).coerceAtLeast(1000))
        }
        popupTries++
        if (popupTries > 4) { status("彈窗關不掉：請手動關掉，關掉後會自動繼續"); if (popupTries > 6) popupTries = 0; return 3000 }
        BotLog.add("popup${if (restartPhase > 0) " (restart flow)" else ""} -> close X ${an.tap2}")
        an.tap2?.let { tap(it.first, it.second) }
        status("關閉彈窗")
        return 1500
    }

    /** v1.96–v1.99: a deck pull (adds a unit) is held back when the holder read just dropped (landing jellies) or the
     *  holder can't take one more lap of a busy seat. Holder / revive relaunches always pass. */
    private fun deckPullHeld(an: Analysis, j: Jelly, now: Long): Boolean {
        val why = guard.deckPull(an, j, now, prevOcc.count { it != null }, kotlin.math.ceil(insertMargin()).toInt(), desperate, planner.incoming(an, 1200))
            ?: run { guard.note?.let { BotLog.add(it); guard.note = null }; return false }
        planner.undoLast(now)
        if (!why.startsWith("insert") || now - lastInsertLog > 1500) { if (why.startsWith("insert")) lastInsertLog = now; BotLog.add(why) }
        return true
    }

    /** The Claw button shows a green "FREE" label or a red count badge when it can be used. */
    private fun clawAvailable(img: Img): Boolean {
        val sc = img.w / 1080f
        fun frac(x0: Int, y0: Int, x1: Int, y1: Int, pred: (Rgb) -> Boolean): Float {
            var n = 0; var k = 0
            var y = (y0 * sc).toInt(); while (y < (y1 * sc).toInt()) { var x = (x0 * sc).toInt(); while (x < (x1 * sc).toInt()) { n++; if (pred(Rgb.of(img.c(x, y)))) k++; x += 4 }; y += 4 }
            return if (n == 0) 0f else k.toFloat() / n
        }
        val freeLabel = frac(360, 2280, 500, 2335) { it.hue in 85f..145f && it.sat > 0.5f && it.v > 0.5f }
        val badge = frac(470, 2270, 530, 2330) { (it.hue >= 345f || it.hue <= 12f) && it.sat > 0.6f && it.v > 0.5f }
        val lock = frac(460, 2260, 530, 2340) { it.hue in 40f..60f && it.sat > 0.6f && it.v > 0.8f }
        // v1.57: no Claws left → the button shows a green "+" (= BUY, 1600 coins). That green circle sits where a
        // count badge would be and partly inside the FREE-label box (measured 0.16 vs the 0.25 threshold — too
        // close). A real FREE label is green on its LEFT part too; the "+" is not. Never open the Claw then.
        val freeLeft = frac(360, 2280, 460, 2335) { it.hue in 85f..145f && it.sat > 0.5f && it.v > 0.5f }
        val plus = frac(470, 2270, 530, 2330) { it.hue in 85f..145f && it.sat > 0.5f && it.v > 0.5f }
        if (plus > 0.4f && freeLeft < 0.1f && badge < 0.25f) return false
        return (freeLabel > 0.25f || badge > 0.25f) && lock < 0.3f
    }

    fun tap(x: Int, y: Int): Boolean {
        BotLog.trace("{\"t\":${System.currentTimeMillis()},\"f\":$curFrame,\"ev\":\"tap\",\"x\":$x,\"y\":$y}")
        return gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 50, x, y, y)
    }

    /** v2.03: one JSON line per analysed frame for replay (frame id matches the incident files) */
    private fun trace(an: Analysis, now: Long, decision: String, reason: String) {
        fun q(v: String) = org.json.JSONObject.quote(v)
        fun j(x: Jelly?) = if (x == null) "null" else "{\"k\":${q(x.key)},\"c\":${q(x.color.toString())},\"a\":${x.ammo ?: "null"},\"cl\":${x.cluster}${if (x.links.isEmpty()) "" else ",\"l\":[" + x.links.joinToString(",") { q(it.key) } + "]"}${if (x.hiddenLink) ",\"h\":1" else ""}}"
        val sb = StringBuilder()
        sb.append("{\"t\":").append(now).append(",\"f\":").append(curFrame).append(",\"s\":").append(q(an.screen.name))
        if (an.screen == Screen.GAME) {
            sb.append(",\"hold\":[").append(an.holder.joinToString(",") { j(it) }).append("]")
            sb.append(",\"deck\":[").append(an.deck.joinToString(",") { j(it) }).append("]")
            sb.append(",\"deck2\":[").append(an.deck2.joinToString(",") { j(it) }).append("]")
            if (an.revive.isNotEmpty()) sb.append(",\"rev\":[").append(an.revive.joinToString(",") { j(it) }).append("]")
            sb.append(",\"belt\":[").append(an.belt.joinToString(",") { "[${it.pos.toInt()},${q(it.color.toString())},${it.ammo ?: "null"}]" }).append("]")
            sb.append(",\"bc\":").append(an.beltCount).append(",\"bcap\":").append(an.beltCap).append(",\"bctr\":").append(an.beltFromCounter)
            an.board?.let { b -> sb.append(",\"board\":{\"c\":${b.cols},\"r\":${b.rows},\"n\":${b.total}}") }
            sb.append(",\"lvl\":").append(q(levelKey ?: "")).append(",\"att\":").append(mem.attempt).append(",\"ptr\":[").append(mem.ptrNow.joinToString(",")).append("]")
        }
        if (decision != "-") sb.append(",\"d\":").append(q(decision)).append(",\"why\":").append(q(reason.take(160)))
        sb.append("}")
        BotLog.trace(sb.toString())
    }

    /** slow drag (no fling): the list follows the finger 1:1, so the scroll distance is exactly dy */
    fun drag(x: Int, y0: Int, y1: Int, ms: Long): Boolean =
        gesture(Path().apply { moveTo(x.toFloat(), y0.toFloat()); lineTo(x.toFloat(), y1.toFloat()) }, ms, x, minOf(y0, y1), maxOf(y0, y1))

    /** consecutive gestures the system cancelled (a real finger on the screen, another auto-clicker, …) */
    @Volatile var gestFailStreak = 0
    @Volatile var lastGestFailAt = 0L

    /**
     * v1.56: the overlay is only made pass-through when the gesture actually touches it. Toggling the window on
     * EVERY tap changed the window layout while the gesture was being injected; in log 20261130_091402 every tap
     * came back "cancelled" ~20 ms after dispatch. Fewer moving parts = fewer reasons for the system to cancel.
     * A cancelled gesture is NOT retried here: the DOWN may already have landed (D03 went out and the Claw opened
     * although both were reported cancelled), and a blind second tap could fire a jelly twice or pick one in the
     * Claw view. The caller re-checks the screen instead.
     */
    private fun gesture(path: Path, ms: Long, x: Int, yTop: Int, yBot: Int): Boolean {
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val latch = CountDownLatch(1)
        var ok = false
        var toggled = false
        val wm = getSystemService(WindowManager::class.java)
        val t0 = System.currentTimeMillis()
        ui.post {
            // (the counter window is not touchable: taps go through it; only the control bar can catch a gesture)
            val v = if (::ov.isInitialized) ov.bar else null
            val lp = if (::ov.isInitialized) ov.barLp else null
            val hits = v != null && lp != null && v.isAttachedToWindow && run {
                val loc = IntArray(2); v.getLocationOnScreen(loc)
                x >= loc[0] - 30 && x <= loc[0] + v.width + 30 && yBot >= loc[1] - 30 && yTop <= loc[1] + v.height + 30
            }
            val send = Runnable {
                val sent = try {
                    dispatchGesture(g, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; latch.countDown() }
                        override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
                    }, null)
                } catch (_: Throwable) { false }
                if (!sent) latch.countDown()
            }
            if (hits) {
                // the gesture lands on our own overlay: make it pass-through first and give the window manager a
                // moment to apply that before the touch is injected
                lp!!.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                try { wm.updateViewLayout(v, lp); toggled = true } catch (_: Throwable) {}
                ui.postDelayed(send, 60)
            } else send.run()
        }
        latch.await(ms + 1200, TimeUnit.MILLISECONDS)
        if (toggled) ui.postDelayed({
            val bv = ov.bar
            ov.barLp?.let { lp -> lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv(); try { wm.updateViewLayout(bv, lp) } catch (_: Throwable) {} }
        }, 150)
        if (ok) gestFailStreak = 0
        else {
            gestFailStreak++; lastGestFailAt = System.currentTimeMillis()
            BotLog.add("gesture failed/cancelled at ($x,$yTop) after ${System.currentTimeMillis() - t0}ms (streak $gestFailStreak${if (toggled) ", overlay toggled" else ""})")
            if (gestFailStreak >= 3) status("點擊一直被系統取消（$gestFailStreak 次）：手指別碰螢幕，並關掉其他自動點擊／懸浮工具")
        }
        return ok
    }
}
