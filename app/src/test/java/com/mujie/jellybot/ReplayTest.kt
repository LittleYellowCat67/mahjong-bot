package com.mujie.jellybot

import org.junit.Test
import java.io.DataInputStream
import java.io.File

/**
 * v2.07 — refactor R1: replay an exported log through ONE Analyzer + Planner, frame after frame, the way the bot saw it.
 *
 *   python3 tools/replay_prep.py jellybot_log_….zip /tmp/replay
 *   gradle testReleaseUnitTest --tests '*ReplayTest*' -Dreplay=/tmp/replay
 *
 * For every incident (≈ 4 s before + 2 s after an Out of Space, model mismatch, dead tap, …) it prints, per frame:
 * what the phone traced (screen, holder, decision) and what the replay reads/decides now, and flags differences.
 * The incident frames are 1/3 scale (upscaled again), so small reading differences are expected; the point is to see
 * a sequence of decisions with its history, and to re-run it after a code change.
 * v2.08: the level memory is replayed too (levelmem.json + the column pointers the phone logged for each frame), and the
 * replay follows the phone: a decision equal to what the phone did is kept as executed (its launch is tracked), any
 * other decision is undone again. Quick-reflex re-sends of the phone are not replayed yet.
 */
class ReplayTest {
    private class Row(val f: Long, val s: String, val hold: List<String>, val deck: List<String>, val d: String?, val why: String?)

    private fun parseTrace(f: File): Map<Long, Row> {
        val out = HashMap<Long, Row>()
        if (!f.exists()) return out
        val fRe = Regex("\"f\":(\\d+)"); val sRe = Regex("\"s\":\"(\\w+)\"")
        val dRe = Regex("\"d\":\"((?:[^\"\\\\]|\\\\.)*)\""); val whyRe = Regex("\"why\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        fun jellies(line: String, field: String): List<String> {
            val i = line.indexOf("\"$field\":["); if (i < 0) return emptyList()
            var depth = 0; var j = i + field.length + 4; val sb = StringBuilder()
            while (j < line.length) { val c = line[j]; if (c == '[') depth++; if (c == ']') { if (depth == 0) break; depth-- }; sb.append(c); j++ }
            return Regex("null|\\{[^}]*\\}").findAll(sb).map { m ->
                if (m.value == "null") "-" else {
                    val k = Regex("\"k\":\"(\\w+)\"").find(m.value)?.groupValues?.get(1) ?: "?"
                    val a = Regex("\"a\":(-?\\d+|null)").find(m.value)?.groupValues?.get(1) ?: "?"
                    "$k:${if (a == "null") "?" else a}"
                }
            }.toList()
        }
        f.forEachLine { line ->
            if (line.contains("\"ev\":")) return@forEachLine
            val fid = fRe.find(line)?.groupValues?.get(1)?.toLong() ?: return@forEachLine
            out[fid] = Row(fid, sRe.find(line)?.groupValues?.get(1) ?: "?", jellies(line, "hold"), jellies(line, "deck"),
                dRe.find(line)?.groupValues?.get(1), whyRe.find(line)?.groupValues?.get(1))
        }
        return out
    }

    private fun load(f: File): Img {
        val ins = DataInputStream(f.inputStream().buffered())
        val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        return Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
    }

    private var verbose = false
    private var lesson = Triple(120.0, 25.0, false)
    private var margin = 1
    private lateinit var store: KvStore

    @Test
    fun replay() {
        val root = File(System.getProperty("replay")?.takeIf { it.isNotEmpty() } ?: return)
        if (!root.isDirectory) return
        val only = System.getProperty("incident")?.takeIf { it.isNotEmpty() }
        verbose = only != null
        // the exported level memory (values are the stored JSON strings)
        val kv = HashMap<String, String>()
        File(root, "levelmem.json").takeIf { it.exists() }?.let { f -> val o = org.json.JSONObject(f.readText()); for (k in o.keys()) kv[k] = o.getString(k) }
        margin = File(root, "device.txt").takeIf { it.exists() }?.readText()?.let { Regex("insertMargin2=([0-9.]+)").find(it)?.groupValues?.get(1)?.toFloat() }?.let { kotlin.math.ceil(it).toInt() } ?: 1
        File(root, "lessons.json").takeIf { it.exists() }?.let { f -> val o = org.json.JSONObject(f.readText())
            lesson = Triple(o.optString("deadW", "120").toDouble(), o.optString("liveW", "25").toDouble(), o.optString("spare", "false").toBoolean()) }
        store = object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } }
        val traces = HashMap<String, Map<Long, Row>>()
        var frames = 0; var screenDiff = 0; var holderDiff = 0; var decisionDiff = 0
        for (dir in root.listFiles()!!.filter { it.isDirectory && (only == null || it.name.contains(only)) }.sortedBy { it.name }) {
            val idx = File(dir, "index.tsv").takeIf { it.exists() }?.readLines()?.map { it.split("\t") + listOf("", "", "") } ?: continue
            val ses = File(dir, "session.txt").takeIf { it.exists() }?.readText()?.trim() ?: ""
            val trace = traces.getOrPut(ses) { parseTrace(File(root, "trace_$ses.jsonl")) }
            println("\n===== ${dir.name} (${idx.size} frames, session $ses, ${trace.size} trace rows)")
            val an = Analyzer(); val pl = Planner(); pl.capTotal = 8; pl.useSolver = true; pl.solveMs = 300   // as on the phone mid-level
            val mem = LevelMemory(store); var memAt = ""
            val guard = TapGuard()
            for (row in idx) {
                val (fs, ts, kind) = row
                val lvl = row[3]; val tryNo = row[4]; val ptrs = row[5]
                val fid = fs.toLong(); val t = ts.toLong()
                val img = load(File(dir, "%06d.raw".format(fid)))
                val a = an.analyze(img)
                frames++
                val phone = trace[fid]
                val hold = a.holder.map { if (it == null) "-" else "${it.key}:${it.ammo ?: "?"}" }
                var d: String? = null; var why = ""
                if (a.screen == Screen.GAME && a.board != null) {
                    val sb = StringBuilder()
                    // memory as the phone had it on this frame
                    val ms = "$lvl/$tryNo/$ptrs"
                    if (lvl.isNotEmpty() && ms != memAt) { memAt = ms; mem.resume(lvl, ptrs.split(",").mapNotNull { it.toIntOrNull() }.toIntArray(), tryNo.toIntOrNull() ?: 1, sb) }
                    if (lvl.isNotEmpty()) mem.applyLinks(a, sb, pl::isTethered)
                    pl.trackBelt(a, t, sb)
                    // the settings BotService gives the planner before every decision
                    pl.deadW = lesson.first; pl.liveW = lesson.second; pl.spareSlot = lesson.third
                    pl.lostBefore = lvl.isNotEmpty() && mem.hasLost; pl.thinkHarder = false
                    pl.fastMs = if (a.beltCount == 0 && a.holder.all { it == null }) 0L else 450L
                    val dec = pl.decide(a, t, sb, if (lvl.isNotEmpty()) mem.future(a) else emptyMap(), if (lvl.isNotEmpty()) mem.avoidNow(a) else emptySet(), mem::moveKey)
                    d = dec?.jelly?.key ?: "wait"; why = dec?.reason ?: sb.lines().lastOrNull { it.isNotBlank() } ?: ""
                    sb.lines().filter { it.startsWith("TSIM") }.forEach { println("      $it") }
                    if (pl.suspectCells.isNotEmpty()) { println("      (miss: ${pl.suspectCells.size} cube(s) to re-read)"); an.recheckCells(pl.suspectCells); pl.suspectCells.clear() }
                    a.log.lines().filter { it.contains("re-read") }.forEach { println("      $it") }
                    guard.observe(a, t)
                    // the phone's last check before a deck pull (same class as on the phone)
                    val held = dec?.jelly?.let { guard.deckPull(a, it, t, an.quickHolder(img).count { q -> q != null }, margin, false, pl.incoming(a, 1200)) }
                    if (held != null) why = "HELD: $held"
                    if (verbose) println(sb.lines().filter { it.startsWith("TSIM") || it.startsWith("  cand") || it.contains("rope") || it.startsWith("levelmem") || it.startsWith("deck groups") || it.startsWith("solver") || it.startsWith("search") }.joinToString("\n") { "      $it" })
                    // follow the phone: keep a launch the phone also made, forget any other
                    if (dec?.jelly != null && (trace[fid]?.d != d || held != null)) pl.undoLast(t)
                }
                val flags = ArrayList<String>()
                if (phone != null) {
                    if (phone.s != a.screen.name) { flags += "SCREEN ${phone.s}->${a.screen}"; screenDiff++ }
                    if (phone.s == "GAME" && a.screen == Screen.GAME) {
                        val pn = phone.hold.count { it != "-" }; val rn = hold.count { it != "-" }
                        if (pn != rn) { flags += "HOLDER $pn->$rn"; holderDiff++ }
                        if (phone.d != null && d != null && phone.d != d) { flags += "DECISION ${phone.d}->$d"; decisionDiff++ }
                    }
                }
                println("f$fid $kind ${a.screen} hold=${hold.joinToString(" ")} deck=${a.deck.joinToString(" ") { "${it.key}:${it.ammo ?: "?"}${if (it.links.isNotEmpty()) "⛓" else ""}" }} " +
                    "belt=${a.beltCount}/${a.beltCap} -> ${d ?: "-"}" + (if (phone != null) " | phone: ${phone.s} hold=${phone.hold.joinToString(" ")} -> ${phone.d ?: "-"}" else " | (no trace row)") +
                    (if (flags.isNotEmpty()) "   <<< ${flags.joinToString(", ")}" else "") + (if (d != null && d != "wait") "  [$why]".take(140) else ""))
            }
        }
        println("\nSUMMARY frames=$frames screen-diff=$screenDiff holder-diff=$holderDiff decision-diff=$decisionDiff")
    }
}
