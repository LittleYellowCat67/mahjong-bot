package com.mujie.jellybot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Remembers the deck of each level across attempts. The deck order is the same every time a
 * level is (re)started, so after one attempt the bot knows jellies hidden deeper than the
 * two visible rows, and the planner can plan the whole level from the start.
 *
 * Per column we store the sequence of jellies (colour, ammo, rope links as (column,row)).
 */
/** v2.08 (refactor R1): where LevelMemory keeps its JSON — SharedPreferences on the phone, a map in the JVM replay */
interface KvStore { fun get(k: String): String?; fun put(k: String, v: String) }

class LevelMemory(private val store: KvStore) {
    constructor(ctx: Context) : this(object : KvStore {
        private val p = ctx.getSharedPreferences("levelmem2", 0)
        override fun get(k: String): String? = p.getString(k, null)
        override fun put(k: String, v: String) { p.edit().putString(k, v).apply() }
    })
    /**
     * [ammo]: number, null = unknown, -1 = ice / cloth, -2 = firework, -3 = rainbow drop (v1.86), -4 = scissors (v1.89).
     * [doubt] (v1.86): a firework / rainbow remembered from an EARLIER attempt. A win streak adds random bonus items
     * to the deck (rainbow drop, firework), and a restart comes after a loss (streak broken), so they may not be there
     * this time. Cleared once seen again; removed when the column moves past it without showing it.
     */
    /** v2.32 [ok]: the colour was confirmed by a clean read (front row with its number, or a settled Claw view with a number) */
    private class E(var rgb: Rgb, var ammo: Int?, val links: MutableSet<String> = HashSet(), var doubt: Boolean = false, var ok: Boolean = false)
    private companion object {
        val CLOTH = Rgb(0xdb, 0xe4, 0xf9)
        const val CH_IDLE = 0; const val CH_LIVE = 1; const val CH_BROKEN = 2        // v2.32 chain anchoring, per column
    }
    /** v1.65: a firework sits at the front of column x and was just tapped away (BotService) */
    fun fireworkGone(x: Int) { val i = colIndex(x); if (i >= 0) pendingAdv[i]++ }
    private var key: String? = null
    private var colX = IntArray(0)
    private var cols = ArrayList<ArrayList<E>>()
    private var ptr = IntArray(0)
    /** v1.62: launches reported by the planner per column, confirmed (or not) by the next observe() */
    private var pendingAdv = IntArray(0)
    /** colours of the front row when the level started: never overwritten, used to recognise a restart */
    private var startSig = ArrayList<Rgb>()
    var attempt = 0; private set
    /** v2.08: column pointers now (written to the trace for the replay) */
    val ptrNow: List<Int> get() = ptr.toList()

    // ---- learning across attempts: the game is deterministic, so the same choices lead to the same loss.
    private class Step(val key: String, val alts: List<String>, val margin: Double, val t: Long, val outlook: Double, val sig: String)
    private val history = ArrayList<Step>()
    /** (moves taken so far, move that led to a loss from there) */
    /** (position signature, move that lost from there). A position = deck pointers + holder colours + rough
     *  board progress — robust to flickering ammo reads and to a different but equivalent move order. */
    private var rules = ArrayList<Pair<String, String>>()
    private var curSig = ""

    fun positionSig(a: Analysis): String {
        val hold = a.holder.filterNotNull().map { "${it.color.r / 40},${it.color.g / 40},${it.color.b / 40}" }.sorted().joinToString(";")
        val tot = (a.board?.total ?: 0) / 80
        return "p${ptr.joinToString(",")}|h$hold|t$tot"
    }

    /** stable name of a move: deck column index, or holder jelly by colour + ammo */
    fun moveKey(j: Jelly): String =
        if (j.inHolder) "H${j.color.r / 40},${j.color.g / 40},${j.color.b / 40}" else "D${colIndex(j.x)}"

    /** moves that lost last time from this same position */
    fun avoidNow(a: Analysis): Set<String> {
        curSig = positionSig(a)
        return rules.filter { it.first == curSig }.map { it.second }.toSet()
    }

    /** v1.56: forget the last recorded move if the tap for it never reached the game */
    fun dropLast(key: String) {
        val last = history.lastOrNull() ?: return
        if (last.key == key && System.currentTimeMillis() - last.t < 5000) history.removeAt(history.size - 1)
    }

    fun record(key: String, alts: List<String>, margin: Double, outlook: Double = 0.0) {
        val now = System.currentTimeMillis()
        val last = history.lastOrNull()
        if (last != null && last.key == key && last.sig == curSig && now - last.t < 2500) return     // a repeated tap of the same move
        history += Step(key, alts, margin, now, outlook, curSig)
    }

    val movesThisAttempt get() = history.size
    val hasLost get() = rules.isNotEmpty() || attempt > 1


    /**
     * The attempt was lost. Every attempt costs a heart, so pick the change that is most likely to matter:
     *  1. find where it went wrong: the first decision after which the bot's own outlook collapsed
     *     (best-line score fell below zero = dead weight piling up in the holder, or dropped by > 300),
     *  2. change the closest decision at or before that point that still has an untried good alternative,
     *     preferring the one whose top two options were scored most alike (the planner was least sure).
     * The rule only applies from exactly the same position, so everything before it is replayed unchanged.
     */
    fun fail(log: StringBuilder) {
        if (key == null || history.isEmpty()) return
        val h = history.map { it.key }
        fun untried(i: Int): Boolean {
            val tried = rules.filter { it.first == history[i].sig }.map { it.second }.toSet() + history[i].key
            return history[i].alts.any { it !in tried }
        }
        var peak = Double.NEGATIVE_INFINITY; var collapse = history.size - 1
        for (i in history.indices) {
            val o = history[i].outlook
            if (o < 0 || (peak > -1e8 && o < peak - 300)) { collapse = i; break }
            peak = maxOf(peak, o)
        }
        // candidates: decisions in a short window ending at the collapse; else anything earlier
        val window = (maxOf(0, collapse - 5)..collapse).filter { untried(it) }
        val pickI = window.minByOrNull { history[it].margin }
            ?: (collapse downTo 0).firstOrNull { untried(it) }
            ?: (history.indices).filter { untried(it) }.maxOrNull()
        val trace = history.mapIndexed { i, st -> "${i}:${st.key}(%.0f)".format(st.outlook) }.joinToString(" ")
        log.append("learn: moves $trace\nlearn: outlook collapsed at move $collapse\n")
        if (pickI == null) { log.append("learn: no decision with an untried alternative — nothing new to try\n"); history.clear(); save(); return }
        rules += history[pickI].sig to h[pickI]
        log.append("learn: next time, after $pickI moves, avoid ${h[pickI]} (margin %.0f, alternatives ${history[pickI].alts})\n".format(history[pickI].margin))
        history.clear(); save()
    }

    // v1.62: new store – memories written before had drifted column pointers (see observe())

    val active get() = key != null
    fun clear() { key = null }

    /**
     * v2.08 (refactor R1, replay only): load [level]'s stored memory as it stood mid-level — column pointers [ptrs] taken
     * from the log's "levelmem: Lxx tryN ptr=[…]" line — without the start-row check (a replay starts mid-level). Never saves.
     */
    fun resume(level: String, ptrs: IntArray, attemptNo: Int, log: StringBuilder): Boolean {
        // the copy whose known depth covers the logged pointers (log 090407: the main L59 entry was the one overwritten by
        // observe mode, known [2,3,3,3] < ptr [1,2,5,8]; the real one was L59#old)
        fun depthOk(r: String) = try { val cs = JSONObject(r).getJSONArray("cols"); (0 until cs.length()).all { cs.getJSONArray(it).length() > ptrs.getOrElse(it) { 0 } } } catch (_: Throwable) { false }
        val cands = listOfNotNull(store.get(level), store.get("$level#old"))
        val raw = cands.firstOrNull { depthOk(it) } ?: cands.firstOrNull() ?: return false
        return try {
            val o = JSONObject(raw)
            val xs = o.getJSONArray("x"); val cs = o.getJSONArray("cols")
            colX = IntArray(xs.length()) { xs.getInt(it) }
            cols = ArrayList()
            for (i in 0 until cs.length()) {
                val ca = cs.getJSONArray(i); val list = ArrayList<E>()
                for (k in 0 until ca.length()) {
                    val e = ca.getJSONObject(k)
                    val l = HashSet<String>(); val la = e.getJSONArray("l"); for (q in 0 until la.length()) l += la.getString(q)
                    list += E(Rgb(e.getInt("r"), e.getInt("g"), e.getInt("b")), if (e.has("a")) e.getInt("a") else null, l, e.optBoolean("d", false), e.optBoolean("ok", false))
                }
                cols += list
            }
            key = level; noSave = true; attempt = attemptNo
            ptr = IntArray(cols.size) { ptrs.getOrElse(it) { 0 } }; pendingAdv = IntArray(cols.size)
            chainReset(emptyList())                       // joined mid-attempt: the true positions are unknown
            history.clear(); rules = ArrayList()
            sanitizeRopes(log)
            log.append("levelmem: $level resumed for replay at ptr=${ptr.toList()} known=${cols.map { it.size }}\n")
            true
        } catch (e: Throwable) { log.append("levelmem resume failed: $e\n"); false }
    }

    /** Called on the first game frame of a level. */
    /** v2.07: a level joined in the middle (front row isn't the remembered start): track it, but never overwrite the stored memory */
    private var noSave = false

    fun begin(level: String, a: Analysis, log: StringBuilder) {
        val fronts = a.deck.sortedBy { it.x }
        key = level; noSave = false
        chainReset(fronts.map { it.color to it.ammo })
        healed = 0; healedNoted = 0; overwritten = 0; overwrittenNoted = 0; reanchored = 0     // v2.32: per-attempt counts
        // v2.07: the main memory first, then the backup kept when a run joined mid-level (log 090407: L59's 6-attempt
        // memory was overwritten by observe mode and only survived as L59#old)
        var mismatchNote: String? = null; var mismatchRaw: String? = null
        for (src in listOf(level, "$level#old")) {
            val raw = store.get(src) ?: continue
            try {
                val o = JSONObject(raw)
                val xs = o.getJSONArray("x"); val cs = o.getJSONArray("cols")
                val loadedX = IntArray(xs.length()) { xs.getInt(it) }
                val loaded = ArrayList<ArrayList<E>>()
                for (i in 0 until cs.length()) {
                    val ca = cs.getJSONArray(i); val list = ArrayList<E>()
                    for (k in 0 until ca.length()) {
                        val e = ca.getJSONObject(k)
                        val l = HashSet<String>(); val la = e.getJSONArray("l"); for (q in 0 until la.length()) l += la.getString(q)
                        val rgb = Rgb(e.getInt("r"), e.getInt("g"), e.getInt("b"))
                        var am: Int? = if (e.has("a")) e.getInt("a") else null
                        // v1.64: before v1.64 a cloth-covered jelly (#dbe4f9) was saved as a WHITE jelly, and could even
                        // get the number of the jelly that later stood there (L25: "white 140/40"). Make it unknown.
                        if (am != -1 && rgb.dist(CLOTH) < 30) am = -1
                        // v2.32: entries saved before v2.32 have no "ok": their colour counts as unconfirmed
                        list += E(rgb, am, l, e.optBoolean("d", false), e.optBoolean("ok", false))
                    }
                    loaded += list
                }
                // same deck? compare with the front row recorded at the start of the level
                val ss = o.optJSONArray("start")
                val start = if (ss != null) (0 until ss.length()).map { val e = ss.getJSONObject(it); Rgb(e.getInt("r"), e.getInt("g"), e.getInt("b")) } else loaded.map { it.firstOrNull()?.rgb ?: Rgb(0, 0, 0) }
                // v2.05b (log 083857, L59): try 1 had a win-streak rainbow drop at the FRONT of c3 (#43f865), try 2 didn't
                // (pink there) -> "front row differs" and the whole memory was thrown away. A column whose remembered first
                // jelly is a bonus item (firework -2 / rainbow -3) matches when the jelly behind it is the front now; that
                // bonus row is dropped.
                val bonusFront = HashSet<Int>()
                val same = loadedX.size == fronts.size && start.size == fronts.size && fronts.indices.all { i ->
                    val xOk = abs(loadedX[i] - fronts[i].x) < 60
                    val col = loaded.getOrNull(i)
                    val bonusOk = col != null && col.size > 1 && (col[0].ammo == -2 || col[0].ammo == -3) && col[1].rgb.dist(fronts[i].color) < 90
                    if (xOk && start[i].dist(fronts[i].color) >= 90 && bonusOk) bonusFront += i
                    xOk && (start[i].dist(fronts[i].color) < 90 || bonusOk)
                }
                if (same) startSig = ArrayList(start.mapIndexed { i, c -> if (i in bonusFront) fronts[i].color else c })
                if (!same) {
                    // v2.03 (logs 064931 / 075347: memory of L56 silently became "attempt 1"): say WHY the remembered deck was
                    // not taken, and keep the old one aside so it can be inspected / restored from the exported zip
                    val why = if (loadedX.size != fronts.size || start.size != fronts.size) "columns ${loadedX.size}/${start.size} vs ${fronts.size} on screen"
                        else fronts.indices.filter { i -> !(abs(loadedX[i] - fronts[i].x) < 60 && start[i].dist(fronts[i].color) < 90) }
                            .joinToString { i -> "c$i start ${start[i]} x${loadedX[i]} vs now ${fronts[i].color} x${fronts[i].x}" }
                    if (src == level) { mismatchNote = why; mismatchRaw = raw }
                    log.append("levelmem: $level ${if (src == level) "remembered deck" else "backup ($src)"} NOT used (front row differs from the remembered start: $why)\n")
                    // v2.07 (log 090407 09:02:30): observe mode started in the middle of L59 -> the front row wasn't the start
                    // -> the 5-attempt memory was overwritten by a "new" one. Most likely we joined mid-level: keep the stored
                    // memory untouched (the next real start of the level will match it again).
                }
                if (same) {
                    colX = loadedX; cols = loaded; ptr = IntArray(cols.size); pendingAdv = IntArray(cols.size)
                    history.clear(); rules = ArrayList()
                    o.optJSONArray("rules")?.let { ra -> for (i in 0 until ra.length()) { val r = ra.getJSONObject(i)
                        if (r.has("s")) rules += r.getString("s") to r.getString("m") } }
                    attempt = o.optInt("attempts", 1) + 1
                    for (i in bonusFront.sortedDescending()) removeEntry(i, 0, log)
                    sanitizeRopes(log)
                    // v1.86: fireworks / rainbow drops of the last attempt may have been win-streak bonus items
                    var nd = 0
                    for (c in cols) for (e in c) if (e.ammo == -2 || e.ammo == -3) { e.doubt = true; nd++ }
                    if (src != level) log.append("levelmem: $level restored from the backup $src\n")
                    log.append("levelmem: $level attempt $attempt, known depth ${cols.map { it.size }}" +
                        (if (nd > 0) ", $nd firework/rainbow kept as 'maybe a streak bonus'" else "") + "\n")
                    save(); return
                }
            } catch (e: Throwable) { log.append("levelmem load failed: $e\n") }
        }
        if (mismatchRaw != null) {
            // a clean start (empty holder, empty belt, no revive row) with a different front row really is a new deck:
            // keep the old one as a backup and start over. Otherwise we most likely joined mid-level: never overwrite.
            val cleanStart = a.holder.all { it == null } && a.beltCount == 0 && a.revive.isEmpty()
            if (cleanStart) store.put("$level#old", mismatchRaw!!)
            else { noSave = true; log.append("levelmem: $level joined mid-level ($mismatchNote; holder/belt not empty): this run's memory is NOT saved, the stored one stays\n") }
        }
        history.clear(); rules = ArrayList()
        colX = fronts.map { it.x }.toIntArray()
        startSig = ArrayList(fronts.map { it.color })
        cols = ArrayList(fronts.map { ArrayList<E>() })
        ptr = IntArray(cols.size); pendingAdv = IntArray(cols.size)
        attempt = 1
        log.append("levelmem: $level new\n")
        observe(a)
    }

    /**
     * The Claw view showed the whole deck: store it (rows counted from the current front of each column).
     * v2.32 (log 20261207, L18 tries 2–14): Claw views read while still opening (x=0.41–0.54) came out darker, without a
     * single number and with phantom ropes; every such read repainted the remembered rows. Measured on the same 18 jellies
     * read settled (14:20:21) and opening (14:20:24): the yellow 20 (#ffff2f -> #e3a50d) was matched to ORANGE, the other
     * 17 kept their family (ClawDimMappingTest). The memory's ammo per colour drifted away from the cubes (orange up to 380
     * for 290 cubes). Now a row read WITHOUT its number only paints a row we know nothing about; a read with its number
     * (a settled view) may correct one and confirms it.
     * [clean] = false (the view never settled): known rows are left alone and no ropes are taken from it.
     */
    fun absorbClaw(cols0: List<Pair<Int, List<Pair<Rgb, Int?>>>>, log: StringBuilder, offset: Int = 0,
                   ropes: List<Pair<Pair<Int, Int>, Pair<Int, Int>>> = emptyList(), clean: Boolean = true) {
        if (key == null) return
        var kept = 0; var painted = 0; var fixed = 0
        // v2.32 (log 20261207, L18): where the true deck position of a column is known (458 column states, from the chain of
        // settled reads) the pointer was right in only 264; every read then wrote its rows at the wrong depth and the memory
        // of the earlier attempts predicted only 68% of the next attempt's Claw rows. Fix: put the pointer at the position the
        // chain of settled reads gives (anchorOnChain), else where the remembered rows match the view (anchorOnClaw).
        lastAnchor.fill(0)
        if (clean && offset == 0 && !legacyOverwrite && (anchorOnChain || anchorOnClaw)) for ((x, rows) in cols0) {
            val c = colIndex(x); if (c < 0 || c >= chainState.size || rows.isEmpty()) continue
            var pos: Int? = null; var how = ""
            if (anchorOnChain) {
                pos = when (chainState[c]) {
                    CH_IDLE -> if (ptr[c] == 0 && chainFront[c]?.let { sameRow(it, rows[0]) } == true) 0 else null
                    CH_LIVE -> chainShift(chainRows[c]!!, rows)?.let { chainPos[c] + it }
                    else -> null
                }
                if (pos == null && chainState[c] == CH_LIVE) { chainState[c] = CH_BROKEN; chainRows[c] = null
                    log.append("levelmem: c$c chain of claw reads ends (the new read lines up with the last one at no single shift)\n") }
                if (pos != null) { chainState[c] = CH_LIVE; chainRows[c] = rows; chainPos[c] = pos; how = "the chain of settled claw reads" }
            }
            // no chain for this column (it never started, or it broke): where do the remembered rows match the view best?
            if (pos == null && anchorOnClaw) { val d = anchorShift(c, rows); if (d != 0) { pos = ptr[c] + d; how = "the remembered rows match the view there" } }
            if (pos == null) continue
            val d = pos - ptr[c]
            if (c < lastAnchor.size) lastAnchor[c] = d
            if (d != 0) {
                log.append("levelmem: c$c pointer ${ptr[c]} -> $pos ($how)\n")
                ptr[c] = pos; pendingAdv[c] = 0; reanchored++
            }
        }
        for ((x, rows) in cols0) {
            val c = colIndex(x); if (c < 0) continue
            for ((k, rc) in rows.withIndex()) {
                val r = ptr[c] + offset + k
                val fresh = cols[c].size <= r
                while (cols[c].size <= r) cols[c] += E(rc.first, null)
                val e = cols[c][r]
                val n = rc.second
                if (legacyOverwrite) { e.rgb = rc.first; n?.let { e.ammo = it }; continue }     // pre-v2.32 behaviour (A/B replays)
                if (fresh) { painted++ }
                else if (n != null && clean) { if (e.rgb.dist(rc.first) >= 45) fixed++; e.rgb = rc.first }
                else if (clean && e.ammo == null && !e.ok) { e.rgb = rc.first; painted++ }
                else { if (e.rgb.dist(rc.first) >= 45) kept++ }
                if (n != null && clean && n >= 0) e.ok = true
                if (n != null && (clean || e.ammo == null)) e.ammo = n
            }
        }
        if (kept > 0 || fixed > 0) log.append("levelmem: claw read ${if (clean) "settled" else "NOT settled"}: $kept remembered colour(s) kept (read without a number), $fixed corrected by a read with its number\n")
        if (!clean && !legacyOverwrite) { log.append("levelmem: absorbed an unsettled claw view (new rows only, no ropes), known depth ${cols.map { it.size }}\n"); save(); return }
        // ropes traced in the Claw view (rows counted from the shown front of each column)
        for ((p, q) in ropes) {
            val xa = cols0.getOrNull(p.first)?.first ?: continue; val xb = cols0.getOrNull(q.first)?.first ?: continue
            val ca = colIndex(xa); val cb = colIndex(xb); if (ca < 0 || cb < 0) continue
            val ra = ptr[ca] + offset + p.second; val rb = ptr[cb] + offset + q.second
            if (p.second < 0 || q.second < 0 || ra < 0 || rb < 0) continue
            while (cols[ca].size <= ra) cols[ca] += E(Rgb(0, 0, 0), null)
            cols[ca][ra].links += "$cb:$rb"
            if (rb < cols[cb].size) cols[cb][rb].links += "$ca:$ra"
        }
        if (ropes.isNotEmpty()) log.append("levelmem: ${ropes.size} rope(s) from the claw view\n")
        log.append("levelmem: absorbed claw view, known depth ${cols.map { it.size }}\n")
        save()
    }

    /** true when some visible column has nothing remembered beyond its second row */
    fun needsPeek(a: Analysis): Boolean {
        if (key == null) return false
        return a.deck.any { f -> val c = colIndex(f.x); c >= 0 && ptr[c] + 2 >= cols[c].size }
    }

    /** v2.25: a column whose known part ends within [rows] jellies of its front (the Claw shows ~5 per column) */
    fun shortSight(a: Analysis, rows: Int = 4): Boolean {
        if (key == null) return false
        return a.deck.any { f -> val c = colIndex(f.x); c >= 0 && cols[c].size - ptr[c] < rows }
    }
    fun knownTotal(): Int = cols.sumOf { it.size }

    /**
     * Columns (by x) whose front jelly was launched by an effective tap.
     * v1.62: only a HINT now. The pointer used to be moved twice for one launch: observe() already noticed the new
     * front on the frames right after the tap and stepped the pointer, then the planner's tap check (≥ 450 ms
     * later) called advance() and stepped it again. From then on every remembered jelly and rope of that column
     * was one row off (log 100228 / 101505: "rope (remembered) … colours don't match"). observe() decides.
     */
    fun advance(xs: List<Int>) {
        for (x in xs) { val i = colIndex(x); if (i >= 0) pendingAdv[i]++ }
    }

    private fun colIndex(x: Int): Int { for (i in colX.indices) if (abs(colX[i] - x) < 60) return i; return -1 }

    /** Record what is visible now: front (row ptr) and second row (ptr+1), ammo and ropes. */
    /** v1.86: messages from observe() (it has no log parameter); BotService drains them */
    val notes = StringBuilder()
    private val log get() = notes

    private fun removeEntry(c: Int, r: Int, log: StringBuilder) {
        cols[c].removeAt(r)
        for ((ci, col) in cols.withIndex()) for (e in col) {
            if (e.links.isEmpty()) continue
            val nl = e.links.mapNotNull { s -> val (lc, lr) = s.split(":").map { it.toInt() }
                when { lc != c || lr < r -> s; lr == r -> null; else -> "$lc:${lr - 1}" } }
            e.links.clear(); e.links += nl
        }
        log.append("levelmem: c$c row $r (firework/rainbow from the last attempt) is not in this deck: removed\n")
    }

    fun observe(a: Analysis) {
        if (key == null) return
        val pos = HashMap<Jelly, Pair<Int, Int>>()
        val seen = HashSet<Int>()
        for (f in a.deck) {
            val c = colIndex(f.x); if (c < 0) continue
            seen += c
            val list = cols[c]; val p = ptr[c]
            // remembered ice that is now a jelly: it melted in place (not a new front)
            if (p < list.size && list[p].ammo == -1 && f.ice == null && !f.cloth && !f.firework) { list[p].rgb = f.color; list[p].ammo = f.ammo; pendingAdv[c] = 0; continue }
            // v1.62: find where the visible front + second row sit in the remembered column (front colour, the
            // jelly behind it, the number when both are known). Prefer the planner's launch count when it fits.
            val s = a.deck2.firstOrNull { abs(it.x - f.x) < 60 }
            fun fits(q: Int): Boolean {
                if (q >= list.size) return false
                val e = list[q]
                // v1.86: rainbow drop; v1.89: scissors
                if (e.ammo == -3) return f.rainbow
                if (f.rainbow) return false
                if (e.ammo == -4) return f.scissors
                if (f.scissors) return false
                // v1.63: an unknown jelly (ice or cloth) further back may now be in front with its real colour
                // v1.65: -2 = firework
                if (e.ammo == -2) return f.firework
                if (e.ammo == -1) return !f.firework && (f.ice != null || f.cloth || q > p)
                if (f.ice != null || f.cloth || f.firework) return false
                if (e.rgb.dist(f.color) >= 60) return false
                // deck numbers don't change while waiting: two known, different numbers = a different jelly
                val ea = e.ammo; val fa = f.ammo
                if (ea != null && fa != null && ea > 0 && fa > 0 && ea != fa) return false
                // v1.86: the jelly behind it, skipping remembered bonus items that may not be there this time
                var qn = q + 1; while (qn < list.size && list[qn].doubt) qn++
                val n = list.getOrNull(qn)
                if (s == null || n == null || n.ammo == -1 || s.ice != null || s.cloth) return true
                if (s.firework || n.ammo == -2) return s.firework && n.ammo == -2
                if (s.rainbow || n.ammo == -3) return s.rainbow && n.ammo == -3
                if (s.scissors || n.ammo == -4) return s.scissors && n.ammo == -4
                return n.rgb.dist(s.color) < 60
            }
            val hint = pendingAdv[c]; pendingAdv[c] = 0
            val np = when {
                hint > 0 && fits(p + hint) -> p + hint
                fits(p) -> p
                else -> (p + 1..p + 3).firstOrNull { fits(it) } ?: when {
                    hint > 0 -> p + hint                                   // beyond what we remember
                    // memory was wrong: overwrite (v2.32: counted — on the phone the rate of this is the memory's error rate)
                    p < list.size -> { list[p].rgb = f.color; list[p].ammo = f.ammo; list[p].links.clear(); overwritten++; p }
                    else -> p
                }
            }
            // v1.86: bonus items of an earlier attempt that we just moved past without seeing: they're not in this deck
            var np2 = np
            for (q in np - 1 downTo p) if (q < list.size && list[q].doubt) { removeEntry(c, q, log); np2-- }
            ptr[c] = np2
        }
        // a column that disappeared from the screen was emptied
        for (c in ptr.indices) if (c !in seen) pendingAdv[c] = 0
        for (j in a.deck + a.deck2) {
            val c = colIndex(j.x); if (c < 0) continue
            val r = ptr[c] + j.row
            while (cols[c].size <= r) cols[c] += E(j.color, null)
            val e = cols[c][r]
            e.doubt = false                                                     // seen in this attempt
            if (j.firework) { e.ammo = -2; e.rgb = j.color }                   // firework (no colour, no ammo)
            else if (j.rainbow) { e.ammo = -3; e.rgb = j.color }               // v1.86: rainbow drop (joker)
            else if (j.scissors) { e.ammo = -4; e.rgb = j.scColor ?: j.color }              // v1.89: scissors (colour = its net)
            else if (e.ammo == -2 || e.ammo == -3 || e.ammo == -4) { e.rgb = j.color; e.ammo = j.ammo }   // remembered a firework/rainbow here, wrongly
            else if (j.ice != null || j.cloth) { e.ammo = -1; e.rgb = j.color }   // ice block / cloth (jelly inside unknown)
            else if (e.ammo == -1) { if (j.row == 0) { e.rgb = j.color; e.ammo = j.ammo } }
            else if (j.row == 0 || e.ammo == null) j.ammo?.let { e.ammo = it }
            // v2.32: the front row (with its number) is the cleanest read there is: it confirms the colour and repairs a
            // remembered one that a bad Claw read had darkened
            if (j.row == 0 && j.ammo != null && j.ice == null && !j.cloth && !j.firework && !j.rainbow && !j.scissors) {
                if (!e.ok && e.rgb.dist(j.color) >= 45) healed++
                // (only a real change is written: the idle wobble moves the colour by a few units every frame)
                if (!e.ok || e.rgb.dist(j.color) >= 24) e.rgb = j.color
                e.ok = true
            }
            pos[j] = c to r
        }
        if (healed > healedNoted && System.currentTimeMillis() - lastHealNote > 5000) {
            lastHealNote = System.currentTimeMillis()
            log.append("levelmem: ${healed - healedNoted} remembered colour(s) repaired from the front row (total $healed this attempt)\n"); healedNoted = healed
        }
        if (overwritten > overwrittenNoted && System.currentTimeMillis() - lastOverwriteNote > 5000) {
            lastOverwriteNote = System.currentTimeMillis()
            log.append("levelmem: ${overwritten - overwrittenNoted} front jelly(s) matched no remembered row near the pointer -> overwritten (total $overwritten this attempt)\n")
            overwrittenNoted = overwritten
        }
        // v2.10 (refactor R2, log 090407/093511: L59's memory had ropes forming groups of 4–6): a rope is only stored when
        // it keeps the remembered group ≤ 3 and each jelly at ≤ 2 ropes; and a rope from a jelly still waiting to one that
        // already left is impossible (a group leaves together) -> dropped.
        var dropped = 0
        for ((_, p) in pos) {
            val e = cols[p.first].getOrNull(p.second) ?: continue
            // (only when it has looked that way for 1.5 s: a twin across two columns leaves one column a frame earlier)
            val nowMs = System.currentTimeMillis()
            val stale = e.links.filter { l -> val (lc, lr) = l.split(":").map { it.toInt() }
                val k = "${p.first}:${p.second}>$l"
                if (lc in ptr.indices && lr < ptr[lc]) { val since = staleSince.getOrPut(k) { nowMs }; nowMs - since > 1500 } else { staleSince.remove(k); false } }
            if (stale.isNotEmpty()) { e.links.removeAll(stale.toSet()); dropped += stale.size
                for (l in stale) { val (lc, lr) = l.split(":").map { it.toInt() }; cols.getOrNull(lc)?.getOrNull(lr)?.links?.remove("${p.first}:${p.second}") } }
        }
        var refused = 0
        for ((j, p) in pos) for (o in j.links) pos[o]?.let { q ->
            val a = "${p.first}:${p.second}"; val b = "${q.first}:${q.second}"
            val ea = cols[p.first][p.second]; val eb = cols[q.first][q.second]
            if (b in ea.links) return@let
            if (ea.links.size >= 2 || eb.links.size >= 2 || groupOf(p.first, p.second).union(groupOf(q.first, q.second)).size > 3) { refused++; return@let }
            ea.links += b; eb.links += a
        }
        if ((dropped > 0 || refused > 0) && System.currentTimeMillis() - lastRopeNote > 5000) {
            lastRopeNote = System.currentTimeMillis()
            log.append("levelmem: ropes — $dropped stale (partner already left) dropped, $refused refused (group would exceed 3 / jelly with 2 ropes)\n")
        }
        save()
    }

    private var lastRopeNote = 0L
    private val staleSince = HashMap<String, Long>()
    private var healed = 0; private var healedNoted = 0; private var lastHealNote = 0L
    /** v2.32: front jellies that matched nothing near the pointer (the memory was wrong there), this attempt */
    var overwritten = 0; private set
    private var overwrittenNoted = 0; private var lastOverwriteNote = 0L
    /** v2.32: true = the pre-v2.32 Claw handling (every read repaints every row), only for A/B replays in tests */
    var legacyOverwrite = false
    /**
     * v2.32: where a column has no chain (below), re-anchor its pointer on a settled Claw view by matching the view against
     * the remembered rows (anchorShift). Replay of log 20261207 / L18 (ClawReplayTest, 217 reads, 458 column states with a
     * known true position): alone it puts 414 of 458 writes at the true depth (the pointer: 264); together with the chain
     * the memory of the earlier attempts predicts 98% of the next attempt's Claw rows (pointer only: 68%) and the remembered
     * ammo totals 1010 for the board's 1010 cubes (pointer only: 1090, 260 above the cubes of their colour).
     */
    var anchorOnClaw = true
    var reanchored = 0; private set
    /** shift applied per column by the last absorbClaw (replays score it against the true deck position) */
    val lastAnchor = IntArray(8)

    /**
     * v2.32: CHAIN ANCHORING. Within one attempt the deck order never changes and the Claw view shows every column from its
     * real front, so between two settled reads a column moved by the unique shift s that lines the new read up with the last
     * one (row k now = row k+s then: colour within L1 60, the same number where both are known, ≥ 2 rows overlapping). The
     * chain of a column starts at the real front: the first settled read of the attempt while its pointer is still 0 and the
     * read's first row is the front seen at the start. From then on the chain gives the true deck position of every settled
     * read, independent of the pointer (which counts launches; log 20261207, L18: right in only 264 of 458 column states,
     * mostly one row behind, sometimes 12–13 rows ahead). A step that lines up at no shift or at several ends the chain of
     * that column for the attempt (then anchorShift, if on, else the pointer). In that log 489 of 512 steps lined up at
     * exactly one shift, 23 at none, 0 at several (tools/claw_truth.py).
     */
    var anchorOnChain = true
    private val chainState = IntArray(8)
    private val chainPos = IntArray(8)
    private val chainRows = arrayOfNulls<List<Pair<Rgb, Int?>>>(8)
    private val chainFront = arrayOfNulls<Pair<Rgb, Int?>>(8)

    private fun chainReset(fronts: List<Pair<Rgb, Int?>>) {
        chainState.fill(CH_IDLE); chainPos.fill(0); chainRows.fill(null); chainFront.fill(null)
        for ((i, f) in fronts.withIndex()) if (i < chainFront.size) chainFront[i] = f
    }

    /** v2.32: the deck moved forward only: every shift s ≥ 0 at which [now] lines up with [prev]; null unless exactly one */
    fun chainShift(prev: List<Pair<Rgb, Int?>>, now: List<Pair<Rgb, Int?>>): Int? {
        var found: Int? = null
        for (s in prev.indices) {
            val ov = minOf(prev.size - s, now.size)
            if (ov < 2) break
            if ((0 until ov).all { sameRow(prev[it + s], now[it]) }) { if (found != null) return null; found = s }
        }
        return found
    }

    private fun sameRow(a: Pair<Rgb, Int?>, b: Pair<Rgb, Int?>) =
        a.first.dist(b.first) < 60 && (a.second == null || b.second == null || a.second == b.second)

    /**
     * Shift d (−3..3) of column [c]'s pointer at which the remembered rows agree best with a settled Claw read of that column
     * (row k of the view = remembered row ptr+d+k; same colour within L1 60 and, when both are known, the same number).
     * 0 unless another shift is clearly better: at least 3 rows agree there, 2 more than at the current pointer, no tie.
     */
    private fun anchorShift(c: Int, rows: List<Pair<Rgb, Int?>>): Int {
        val list = cols[c]; val p = ptr[c]
        fun score(d: Int): Int {
            if (p + d < 0) return -1
            var s = 0
            for ((k, rc) in rows.withIndex()) {
                val e = list.getOrNull(p + d + k) ?: break
                val (col, n) = rc
                val ice = n == -1 || e.ammo == -1
                if (ice) { if (n == -1 && e.ammo == -1) s++; continue }
                if (e.ammo != null && e.ammo!! < -1) continue                  // firework / rainbow / scissors rows: no evidence
                if (e.rgb.dist(col) >= 60) continue
                if (n != null && e.ammo != null && n != e.ammo) continue
                if (n != null && e.ammo != null) s++ else if (e.ok) s++        // a match on colour alone counts only for a confirmed row
            }
            return s
        }
        val s0 = score(0)
        var best = 0; var bestS = s0; var tie = false
        for (d in -3..3) {
            if (d == 0) continue
            val s = score(d)
            if (s > bestS) { best = d; bestS = s; tie = false } else if (s == bestS && best != 0) tie = true
        }
        return if (best != 0 && !tie && bestS >= 3 && bestS >= s0 + 2) best else 0
    }

    /** v2.32 (tests / replays): (colour, ammo, confirmed) of a remembered row, or null */
    fun entry(col: Int, row: Int): Triple<Rgb, Int?, Boolean>? = cols.getOrNull(col)?.getOrNull(row)?.let { Triple(it.rgb, it.ammo, it.ok) }
    /** v2.32 (replays): put the column pointers where the log says they were */
    fun replayPointers(p: IntArray) { if (key != null && p.size == cols.size) { ptr = p.copyOf(); pendingAdv = IntArray(cols.size) } }
    /** v2.32 (replays): every remembered (colour, ammo) */
    fun allEntries(): List<Pair<Rgb, Int?>> = cols.flatMap { c -> c.map { it.rgb to it.ammo } }
    /** v2.32 (replays): a copy of the remembered columns, row 0 = the start of the deck */
    fun columns(): List<List<Pair<Rgb, Int?>>> = cols.map { c -> c.map { it.rgb to it.ammo } }

    /** v2.32: remembered entries whose colour is confirmed / all entries (for LEVEL_START and the Claw log) */
    fun colourTrust(): String = if (key == null) "-" else "${cols.sumOf { c -> c.count { it.ok } }}/${cols.sumOf { it.size }} confirmed"

    /** remembered group (column, row) of a memory entry, by its stored ropes */
    private fun groupOf(c: Int, r: Int): Set<String> {
        val seen = LinkedHashSet<String>(); val q = ArrayDeque<String>(); q += "$c:$r"
        while (q.isNotEmpty() && seen.size < 10) {
            val k = q.removeFirst(); if (!seen.add(k)) continue
            val (kc, kr) = k.split(":").map { it.toInt() }
            cols.getOrNull(kc)?.getOrNull(kr)?.links?.forEach { if (it !in seen) q += it }
        }
        return seen
    }

    /** v2.10: on load, a remembered group of more than 3 is contradictory (misread ropes piled up): clear its ropes */
    private fun sanitizeRopes(log: StringBuilder) {
        var cleared = 0
        for (c in cols.indices) for (r in cols[c].indices) {
            val g = groupOf(c, r)
            if (g.size > 3) for (k in g) { val (kc, kr) = k.split(":").map { it.toInt() }; cols.getOrNull(kc)?.getOrNull(kr)?.let { cleared += it.links.size; it.links.clear() } }
        }
        if (cleared > 0) log.append("levelmem: $cleared remembered rope ends cleared (groups of more than 3 = misread ropes)\n")
    }

    /**
     * Ropes remembered from the Claw view, applied to what is on screen: a visible pair gets linked; a jelly whose
     * partner is still deeper in the deck can't be launched yet (hiddenLink).
     */
    fun applyLinks(a: Analysis, log: StringBuilder, tethered: (Jelly) -> Boolean = { false }) {
        if (key == null) return
        val vis = HashMap<Pair<Int, Int>, Jelly>()
        for (j in a.deck + a.deck2) { val c = colIndex(j.x); if (c >= 0) vis[c to ptr[c] + j.row] = j }
        for ((pos, j) in vis) {
            val e = cols[pos.first].getOrNull(pos.second) ?: continue
            for (l in e.links) {
                val (lc, lr) = l.split(":").map { it.toInt() }
                if (lc !in ptr.indices) continue
                val o = vis[lc to lr]
                // v1.60/62: only trust a remembered rope when both ends still show the colours we stored for them,
                // and never when EITHER end already has a live rope (seen on screen now) to a third jelly:
                // ropes between the two visible rows are drawn on screen, the live view wins.
                if (o != null) {
                    if (o in j.links) continue
                    // v1.67: every cloth looks the same, so the colour check below can't tell WHICH jelly the memory
                    // means (log 122448: a remembered D01-D11 rope to a cloth blocked the yellow 20 although no rope
                    // was on screen, and the bot waited with nothing to do). Live ropes to a cloth still count.
                    if (j.cloth || o.cloth || j.firework || o.firework) { log.append("rope (remembered) ${j.key}-${o.key} ignored: can't verify a cloth/firework end\n"); continue }
                    // v1.76 (log 150650, L32 try 2): a remembered D02-D11 rope tied the yellow 40 to the purple 20 although
                    // no rope was drawn between them (both on screen), every front jelly looked tied -> STUCK x6 -> stop.
                    // Both ends are visible, so the screen decides: no rope drawn = no rope. If the rope detector missed
                    // one, the tap simply does nothing and the v1.75 "try once, then TETHERED" rule takes over.
                    // v2.07 (log 090407, L59): the try was made and did nothing (TETHERED) -> the memory was right after all
                    // (rope hidden behind other jellies): use it, so the planner sees the whole group and waits for it.
                    if ((tethered(j) || tethered(o)) && j.links.size < 2 && o.links.size < 2) {
                        j.links += o; o.links += j
                        log.append("rope (remembered) ${j.key}-${o.key} used: not drawn, but a tap already proved ${if (tethered(j)) j.key else o.key} is tied\n"); continue
                    }
                    log.append("rope (remembered) ${j.key}-${o.key} ignored: both ends on screen and no rope drawn (try once instead)\n"); continue
                }
                else if (lr > ptr[lc] + 1 && j.row == 0 && !j.hiddenLink && e.rgb.dist(j.color) <= 60 && j.links.isEmpty()) {
                    // v2.23 (log 161639, L61 try8): remembered D00 red 40 -> c2 r10 and D01 pink 40 -> c2 r6 made both front
                    // jellies "wait" for 5+ minutes (596 times), no rope was drawn on either, nothing else could clear,
                    // DEAD END -> restart. The user: red, cyan, yellow could go and open the purple. A rope to a deeper
                    // partner is drawn going down from the front jelly (the Analyzer marks that as hiddenLink itself), so a
                    // memory-only deep rope is a guess: same rule as v1.76, try once; only a tap that did nothing
                    // (TETHERED) makes the memory count.
                    if (tethered(j)) { j.hiddenLink = true; log.append("rope (remembered) ${j.key} -> deeper partner c$lc r$lr: wait (a tap already proved it is tied)\n") }
                    else log.append("rope (remembered) ${j.key} -> deeper partner c$lc r$lr ignored: no rope drawn (try once instead)\n")
                }
            }
        }
    }

    /** Remembered jellies deeper than the screen, per column index (sorted by x), with links relative to the current front. */
    fun future(a: Analysis): Map<Int, List<FutureJelly>> {
        if (key == null) return emptyMap()
        val fronts = a.deck.sortedBy { it.x }
        val out = HashMap<Int, List<FutureJelly>>()
        for ((ci, f) in fronts.withIndex()) {
            val c = colIndex(f.x); if (c < 0) continue
            val list = cols[c]
            val start = ptr[c] + 2
            if (start >= list.size) continue
            // v1.86: stop at a bonus item that may not exist this attempt (rows behind it would be off by one)
            var end = start; while (end < list.size && !list[end].doubt) end++
            if (end == start) continue
            out[ci] = (start until end).map { r ->
                val e = list[r]
                val links = e.links.mapNotNull { s ->
                    val (lc, lr) = s.split(":").map { it.toInt() }
                    val fci = fronts.indexOfFirst { abs(it.x - colX.getOrElse(lc) { -999 }) < 60 }
                    if (fci < 0) null else fci to (lr - ptr[lc])
                }
                FutureJelly(e.rgb, e.ammo, links, e.ok)
            }
        }
        return out
    }

    fun summary(): String = if (key == null) "-" else "$key try$attempt ptr=${ptr.toList()} known=${cols.map { it.size }} moves=${history.size} rules=${rules.size}"

    /** v1.79: observe() runs every frame; only write when something actually changed */
    private var lastSaved = ""
    private fun save() {
        val k = key ?: return
        if (noSave) return
        val o = JSONObject()
        o.put("x", JSONArray(colX.toList()))
        o.put("attempts", attempt)
        o.put("start", JSONArray(startSig.map { JSONObject().apply { put("r", it.r); put("g", it.g); put("b", it.b) } }))
        val cs = JSONArray()
        for (c in cols) {
            val ca = JSONArray()
            for (e in c) ca.put(JSONObject().apply {
                put("r", e.rgb.r); put("g", e.rgb.g); put("b", e.rgb.b); e.ammo?.let { put("a", it) }; put("l", JSONArray(e.links.toList())); if (e.doubt) put("d", true); if (e.ok) put("ok", true)
            })
            cs.put(ca)
        }
        o.put("cols", cs)
        o.put("rules", JSONArray(rules.map { (sg, m) -> JSONObject().apply { put("s", sg); put("m", m) } }))
        val txt = o.toString()
        if ("$k|$txt" == lastSaved) return
        lastSaved = "$k|$txt"
        store.put(k, txt)
    }
}
