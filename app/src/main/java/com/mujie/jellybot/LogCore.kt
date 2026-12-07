package com.mujie.jellybot

/**
 * v2.32 (user 12/07 "Log 資訊完整化"): the pure part of the logger, JVM-tested in LogCoreTest.
 *
 * Line format (one block = one BotLog.add call, written contiguously):
 *   14:56:15.675 I [L18#11 d64] TAP D01(297,1233)#fffca9 a=40 cl=5 : plan d8 …     <- first line: level + context
 *   14:56:15.675 D | belt speed=0.693 u/ms lap≈5.1s                                 <- continuation lines: level + "|"
 * Levels: D(EBUG) analysis / search internals, I(NFO) decisions and state changes, W(ARN) the bot's own faults and
 * anomalies, E(RROR) exceptions and failures. Context: level key, attempt number, decision counter of the attempt.
 * Old call sites keep calling BotLog.add(text): every line is classified by [LogClassifier]; new code can force a level.
 */
enum class LogLevel(val letter: Char) {
    DEBUG('D'), INFO('I'), WARN('W'), ERROR('E');

    companion object {
        fun parse(s: String?): LogLevel? {
            if (s.isNullOrBlank()) return null
            return values().firstOrNull { it.name.equals(s.trim(), true) || (s.trim().length == 1 && it.letter.equals(s.trim()[0], true)) }
        }
    }
}

/** Which level / attempt / decision a line belongs to; printed as [L18#3 d42] (or [-] outside a level). */
class LogCtx {
    @Volatile var level: String = ""
    @Volatile var attempt: Int = 0
    @Volatile var decision: Int = 0
    @Volatile var frame: Long = 0L
    fun tag(): String = if (level.isEmpty()) "[-]" else "[$level#$attempt d$decision]"
    fun enterLevel(key: String, attemptNo: Int) { level = key; attempt = attemptNo; decision = 0 }
    fun leaveLevel() { level = ""; attempt = 0; decision = 0 }
    /** next decision id of this attempt */
    fun nextDecision(): Int { decision++; return decision }
}

object LogClassifier {
    private val ERR = listOf("step error", "Exception", "OutOfMemory", "StackOverflow", " failed:", "failed to start", "save failed",
        "load failed", "write failed", "encoder error", "FATAL")
    /** the bot's own faults, anomalies and lost attempts */
    private val WARN = listOf("!!", "TAP NO EFFECT", "COLOUR CHECK", "COLOUR REPAIR", "gesture failed", "cancelled", "held back", "timed out",
        "NOT used", "misread", "=== STALLED", "=== DEAD END", "=== STUCK", "=== OUT OF SPACE", "OUT OF LIVES",
        "doomed", "never paused", "previous tap had no effect", "not settled",
        "thought move dropped", "lapse: window shot failed", "lapse: falling back", "can't be read")
    /** analysis dumps and search internals: DEBUG wherever they appear */
    private val DETAIL_PREFIX = listOf("frame ", "digits(", "ice(", "counter:", "counter=", "cells:", "holder=[", "deck=[", "deck2=[",
        "belt=[", "board ", "belt speed", "belt=", "holderGroups=", "deck groups:", "ammo vs cubes", "search:", "first ", "line ",
        "cand ", "TSIM", "solver", "time: analyze", "rope (", "probes=", "claw deck", "claw ropes", "returned:", "reservation ",
        "checking tap effect", "progress watch", "ocr(", "group landing gap", "not re-firing", "revive row:", "nets:", "hidden rope",
        "claw view panel", "popup pauseG", "popup playOnG", "green=", "claimX2 blue", "menu playG", "out of space: playOnY",
        "holder H", "(solver", "(seat wait", "levelmem: ropes", "levelmem: absorbed")
    private val CLUSTER_LINE = Regex("^[A-Z]: #[0-9a-f]{6} n=\\d+")
    private val BOARD_ROW = Regex("^[.A-Z0-9]{6,}$")
    private val MEM_FRAME = Regex("^levelmem: \\S+ try\\d+ ptr=")

    fun isBoardRow(line: String) = BOARD_ROW.matches(line.trim())

    /** level of one line of a block; [first] = the block's first line (defaults to INFO, continuation lines to DEBUG) */
    fun classify(line: String, first: Boolean): LogLevel {
        val t = line.trimStart()
        if (ERR.any { line.contains(it) }) return LogLevel.ERROR
        if (WARN.any { line.contains(it) }) return LogLevel.WARN
        if (t.startsWith("OUTCOME ")) return if (t.contains(" MISS")) LogLevel.WARN else LogLevel.INFO
        if (DETAIL_PREFIX.any { t.startsWith(it) } || CLUSTER_LINE.containsMatchIn(t) || BOARD_ROW.matches(t) || MEM_FRAME.containsMatchIn(t))
            return LogLevel.DEBUG
        return if (first) LogLevel.INFO else LogLevel.DEBUG
    }
}

object LogFormat {
    fun first(stamp: String, lvl: LogLevel, ctx: String, line: String) = "$stamp ${lvl.letter} $ctx $line"
    fun cont(stamp: String, lvl: LogLevel, line: String) = "$stamp ${lvl.letter} | $line"
    /** for log parsers: strips "HH:mm:ss.SSS L [ctx] " / "HH:mm:ss.SSS L | " (and the pre-v2.32 "HH:mm:ss.SSS ") */
    val PARSE = Regex("^(\\d\\d):(\\d\\d):(\\d\\d)\\.(\\d{3}) (?:([DIWE]) (?:\\[[^\\]]*\\] |\\| ))?(.*)$")

    /** key=value pairs of an event line; values with spaces or quotes are quoted */
    fun kv(fields: List<Pair<String, Any?>>): String = fields.joinToString(" ") { (k, v) -> "$k=${value(v)}" }

    private fun value(v: Any?): String {
        val s = when (v) {
            null -> "-"
            is Double -> if (v == Math.floor(v) && kotlin.math.abs(v) < 1e9) v.toLong().toString() else "%.2f".format(java.util.Locale.US, v)
            is Float -> "%.2f".format(java.util.Locale.US, v)
            is Collection<*> -> v.joinToString(",", "[", "]")
            is IntArray -> v.joinToString(",", "[", "]")
            else -> v.toString()
        }
        return if (s.isEmpty() || s.any { it == ' ' || it == '"' || it == '=' }) "\"" + s.replace("\"", "'") + "\"" else s
    }

    /** one JSON object for the trace file (no org.json needed: tests and the phone share it) */
    fun json(t: Long, type: String, ctx: LogCtx, fields: List<Pair<String, Any?>>): String {
        val sb = StringBuilder()
        sb.append("{\"t\":").append(t).append(",\"ev\":").append(q(type))
        if (ctx.level.isNotEmpty()) sb.append(",\"lvl\":").append(q(ctx.level)).append(",\"att\":").append(ctx.attempt).append(",\"dec\":").append(ctx.decision)
        sb.append(",\"f\":").append(ctx.frame)
        for ((k, v) in fields) {
            if (k in RESERVED) continue            // the context keys above win (a duplicate key is invalid JSON)
            sb.append(',').append(q(k)).append(':')
            when (v) {
                null -> sb.append("null")
                is Boolean -> sb.append(v)
                is Int, is Long -> sb.append(v)
                is Double -> sb.append(if (v.isFinite()) "%.3f".format(java.util.Locale.US, v) else "null")
                is Float -> sb.append(if (v.isFinite()) "%.3f".format(java.util.Locale.US, v) else "null")
                is Collection<*> -> sb.append(v.joinToString(",", "[", "]") { x -> if (x is Number) x.toString() else q(x.toString()) })
                is IntArray -> sb.append(v.joinToString(",", "[", "]"))
                else -> sb.append(q(v.toString()))
            }
        }
        return sb.append('}').toString()
    }

    private val RESERVED = setOf("t", "ev", "lvl", "att", "dec", "f")

    fun q(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }
}

/**
 * Suppresses a single-line message repeated within [windowMs] (log 20261207 14:17: "popup -> close X (676, 259)" 20 times in
 * 66 s). The first one is written; the repeats are counted and reported in one line when the window is over or when the
 * message comes back after it. At most two lines per window per message, whatever the repeat rate.
 */
class LogDeduper(private val windowMs: Long = 15_000L, private val maxKeys: Int = 64) {
    private class E(var emittedAt: Long, var firstSup: Long = 0L, var lastSup: Long = 0L, var suppressed: Int = 0)
    private val map = LinkedHashMap<String, E>(32, 0.75f, true)
    var suppressedTotal = 0L; private set

    /** true = write [msg] now. Summary lines that are due are appended to [due] (write them before [msg]). */
    fun offer(msg: String, now: Long, due: MutableList<String>): Boolean {
        sweep(now, due)
        val e = map[msg]
        if (e != null && now - e.emittedAt < windowMs) {
            if (e.suppressed == 0) e.firstSup = now
            e.suppressed++; e.lastSup = now; suppressedTotal++
            return false
        }
        if (e != null && e.suppressed > 0) { due += summary(msg, e); e.suppressed = 0 }
        if (e != null) e.emittedAt = now else map[msg] = E(now)
        while (map.size > maxKeys) {
            val k = map.keys.first(); val old = map.remove(k)!!
            if (old.suppressed > 0) due += summary(k, old)
        }
        return true
    }

    /** summaries of repeats whose window is over */
    fun sweep(now: Long, due: MutableList<String>) {
        for ((k, e) in map) if (e.suppressed > 0 && now - e.emittedAt >= windowMs) { due += summary(k, e); e.suppressed = 0 }
    }

    private fun summary(msg: String, e: E): String {
        val span = (e.lastSup - e.emittedAt).coerceAtLeast(0) / 100 / 10.0
        val head = if (msg.length > 70) msg.take(67) + "..." else msg
        return "(repeated ${e.suppressed}x more within ${span}s: \"$head\")"
    }
}

/**
 * Board ASCII (≈40 lines per analysis, printed on every decision and wait) is written only when it changed; otherwise one
 * line points back to the last copy. Log 20261207: 3146 "wait" blocks each carried the same board.
 */
class BoardDedup {
    private var lastHash = 0; private var lastStamp = ""
    fun compact(lines: List<String>, stamp: String): List<String> {
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            if (!LogClassifier.isBoardRow(lines[i])) { out += lines[i]; i++; continue }
            var j = i; var h = 17
            while (j < lines.size && LogClassifier.isBoardRow(lines[j])) { h = h * 31 + lines[j].hashCode(); j++ }
            if (j - i >= 4 && h == lastHash) out += "(board ascii unchanged since $lastStamp, ${j - i} rows)"
            else { for (k in i until j) out += lines[k]; if (j - i >= 4) { lastHash = h; lastStamp = stamp } }
            i = j
        }
        return out
    }
}

/** timing / count statistics for the PERF line (thread-safe, bounded memory) */
class PerfStats(private val cap: Int = 512) {
    class Summary(val count: Long, val avg: Double, val p50: Long, val p95: Long, val max: Long)
    private class Series(cap: Int) { val v = LongArray(cap); var n = 0; var count = 0L; var sum = 0L; var max = 0L }
    private val m = LinkedHashMap<String, Series>()

    @Synchronized fun add(name: String, value: Long) {
        val s = m.getOrPut(name) { Series(cap) }
        s.v[s.n % cap] = value; s.n++; s.count++; s.sum += value; if (value > s.max) s.max = value
    }

    @Synchronized fun snapshot(reset: Boolean = true): Map<String, Summary> {
        val out = LinkedHashMap<String, Summary>()
        for ((k, s) in m) {
            if (s.count == 0L) continue
            val k2 = minOf(s.n, cap); val arr = s.v.copyOf(k2); arr.sort()
            fun pct(p: Double) = arr[((k2 - 1) * p).toInt().coerceIn(0, k2 - 1)]
            out[k] = Summary(s.count, s.sum.toDouble() / s.count, pct(0.5), pct(0.95), s.max)
        }
        if (reset) m.clear()
        return out
    }
}
