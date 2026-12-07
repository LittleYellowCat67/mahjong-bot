package com.mujie.jellybot

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Debug trace for Claude.
 *  - log.txt: the last 12000 lines (quick look), as before.
 *  - v2.03 logs/: the WHOLE log on disk (rotating files, ~32 MB), so nothing is cut off any more.
 *  - v2.03 trace/: one JSON line per analysed frame (frame id, screen, holder, deck, belt, board, decision) for replay.
 *    v2.32: plus one JSON line per EVENT ("ev": LEVEL_START, LEVEL_END, DECISION, DIFF, PERF, LEARN, LAPSE, …).
 *  - v2.03 incidents/: on Out of Space, model mismatch, dead tap, dead end, memory reset, ad start, … the ~4 s of frames
 *    BEFORE the event (ring buffer, half scale since v2.08) and ~2 s after, plus the event frame at full resolution.
 *  - frames/: the rolling 60 decision frames (1/3 scale JPEG + text), as before.
 *  - levelmem.json / lessons.json: the stored level memory and lessons at export time.
 *  - v2.32 events.txt (every EV line of the session) and README.txt (how to read all of this).
 *
 * v2.32 (user 12/07 "Log 資訊完整化"): levels D/I/W/E, context [level#attempt dDecision] on every block, repeated one-line
 * messages counted instead of written, the board ASCII only when it changed, a "compact" mode (DEBUG lines stay in the
 * in-memory ring and the incident snapshots, but are not written to logs/), structured events, PERF lines.
 * All disk work runs on one background thread so logging does not slow the bot down.
 */
object BotLog {
    const val FORMAT = "v2.32"
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var frameIdx = 0
    private val io = Executors.newSingleThreadExecutor()
    private const val KEEP = 60
    private var app: Context? = null
    private val sessionStart = Date()
    private val session = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(sessionStart)

    /** which level / attempt / decision the next lines belong to (BotService keeps it up to date) */
    val ctx = LogCtx()
    /** compact mode: DEBUG lines are not written to logs/ (they stay in log.txt's ring and the incident tails) */
    @Volatile var compact = false
    /** timings for the PERF line */
    val perf = PerfStats()
    private val dedup = LogDeduper()
    private val boardDedup = BoardDedup()
    /** every event line of the session (kept apart, so a busy log can't push them out) */
    private val events = ArrayDeque<String>()
    @Volatile var bytesWritten = 0L; private set
    @Volatile var linesDropped = 0L; private set
    val suppressedRepeats get() = dedup.suppressedTotal

    // ---- whole log + trace on disk (rotating)
    private const val ROTATE_BYTES = 8L shl 20
    private const val KEEP_FILES = 4
    private class Sink(val dir: String, val ext: String, val header: Boolean) {
        var w: BufferedWriter? = null; var file: File? = null; var part = 0; var pending = 0
    }
    private val logSink = Sink("logs", "txt", true)
    private val traceSink = Sink("trace", "jsonl", false)

    /** call once (BotService.onCreate / MainActivity): gives the logger a place on disk */
    fun init(ctx: Context) { if (app == null) app = ctx.applicationContext }

    /** (runs on the io thread: its own formatters, SimpleDateFormat is not thread-safe) */
    private fun header(part: Int): String {
        val full = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)
        return "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())} I [-] === LOG FILE part $part of session $session (started ${full.format(sessionStart)}, now ${full.format(Date())}); " +
            "format $FORMAT: 'HH:mm:ss.SSS L [level#attempt dDecision] message', continuation lines 'HH:mm:ss.SSS L | …', L = D/I/W/E; " +
            "mode ${if (compact) "compact (DEBUG not written here)" else "full"}; device ${Build.MANUFACTURER} ${Build.MODEL} sdk ${Build.VERSION.SDK_INT}"
    }

    private fun write(s: Sink, text: String) {
        val c = app ?: return
        try {
            var w = s.w
            if (w == null || (s.file?.length() ?: 0L) > ROTATE_BYTES) {
                w?.close()
                val dir = File(c.filesDir, s.dir).apply { mkdirs() }
                s.file = File(dir, "${session}_%02d.${s.ext}".format(s.part++))
                w = s.file!!.bufferedWriter(); s.w = w
                dir.listFiles()?.sortedBy { it.name }?.dropLast(KEEP_FILES)?.forEach { it.delete() }
                if (s.header) w.append(header(s.part - 1)).append('\n')
            }
            w.append(text).append('\n')
            bytesWritten += text.length + 1
            if (++s.pending >= 40) { w.flush(); s.pending = 0 }
        } catch (_: Throwable) {}
    }

    /** a message with its level taken from its content (all call sites before v2.32) */
    fun add(s: String) = emit(s, null)
    fun d(s: String) = emit(s, LogLevel.DEBUG)
    fun i(s: String) = emit(s, LogLevel.INFO)
    fun w(s: String) = emit(s, LogLevel.WARN)
    fun e(s: String, t: Throwable? = null) = emit(if (t == null) s else s + "\n" + t.stackTraceToString().take(1500), LogLevel.ERROR)

    /**
     * A structured event: one line "EV TYPE k=v …" in the log and one JSON object in the trace file. [lvl] defaults to INFO.
     * Types used: LEVEL_START, LEVEL_END, DECISION, DIFF, LEARN, PERF, LAPSE, CLAW, SETTINGS, STATE.
     */
    fun event(type: String, vararg fields: Pair<String, Any?>, lvl: LogLevel = LogLevel.INFO) {
        val list = fields.toList()
        val line = "EV $type ${LogFormat.kv(list)}"
        emit(line, lvl)
        val js = LogFormat.json(System.currentTimeMillis(), type, ctx, list)
        io.execute { write(traceSink, js) }
        synchronized(this) {
            events.addLast("${fmt.format(Date())} ${lvl.letter} ${ctx.tag()} $line")
            while (events.size > 5000) events.removeFirst()
        }
    }

    @Synchronized private fun emit(s: String, forced: LogLevel?) {
        val now = System.currentTimeMillis()
        val stamp = fmt.format(Date(now))
        val raw = s.trimEnd().lines()
        val src = if (compact || raw.size < 6) raw else boardDedup.compact(raw, stamp)
        val tag = ctx.tag()
        val out = ArrayList<String>(src.size)
        val disk = ArrayList<String>(src.size)
        src.forEachIndexed { k, line ->
            val lvl = if (k == 0 && forced != null) forced else LogClassifier.classify(line, k == 0)
            val f = if (k == 0) LogFormat.first(stamp, lvl, tag, line) else LogFormat.cont(stamp, lvl, line)
            out += f
            if (!compact || lvl != LogLevel.DEBUG) disk += f else linesDropped++
        }
        // one-line messages repeated within 15 s are counted, not written (both the ring and the file)
        val due = ArrayList<String>()
        val keep = src.size != 1 || forced == LogLevel.ERROR || src[0].startsWith("EV ") || dedup.offer(src[0], now, due)
        for (d in due) { val l = LogFormat.first(stamp, LogLevel.INFO, tag, d); lines.addLast(l); io.execute { write(logSink, l) } }
        if (keep) {
            for (l in out) lines.addLast(l)
            if (disk.isNotEmpty()) { val block = disk.joinToString("\n"); io.execute { write(logSink, block) } }
        }
        while (lines.size > 12000) lines.removeFirst()
        incidentTag(s)?.let { armIncident(it) }
        faultOf(s)?.let { lastFaultAt = now; lastFault = it }
    }

    /**
     * v2.10 (refactor R2, review E-2): the bot's OWN mistakes — a dead tap, a board model that didn't match, a misread rope
     * group, a holder misread. A loss right after one of these says nothing about strategy (Lessons must not learn from it).
     */
    @Volatile var lastFaultAt = 0L; private set
    @Volatile var lastFault = ""; private set
    private fun faultOf(s: String): String? = when {
        s.contains("TAP NO EFFECT") -> "dead holder tap"
        s.contains("previous tap had no effect") && !s.contains("cancelled") -> "dead deck tap (rope?)"
        s.contains("!! model mismatch") -> "board model mismatch"
        s.contains("a rope is misread") -> "misread rope group"
        s.contains("held back: holder read") -> "holder misread"
        else -> null
    }

    /** one JSON object (already serialised) per analysed frame */
    fun trace(json: String) { io.execute { write(traceSink, json) } }

    // ---- frame ring + incidents
    /** v2.08: ring frames are HALF size (540×1200) kept as JPEG bytes — 1/3 size was too small to replay ropes */
    private class Small(val id: Long, val t: Long, @Volatile var jpg: ByteArray?)
    private const val RING = 20            // ~4 s at the bot's 150–300 ms step
    private const val AFTER = 10           // ~2 s after the event
    private const val MAX_INCIDENTS = 12
    private val ring = ArrayDeque<Small>()
    var frameSeq = 0L; private set
    private class Incident(val tag: String, val dir: File, var left: Int)
    private var armedTag: String? = null
    private val open = ArrayList<Incident>()
    private val lastIncident = HashMap<String, Long>()

    private fun incidentTag(s: String): String? = when {
        s.contains("=== OUT OF SPACE") -> "oos"
        s.contains("!! model mismatch") -> "mismatch"
        s.contains("TAP NO EFFECT") -> "noeffect"
        s.contains("=== DEAD END") -> "deadend"
        s.contains("=== STALLED") -> "stalled"
        s.contains("remembered deck NOT used") || Regex("levelmem: \\S+ new").containsMatchIn(s) -> "memreset"
        s.contains("=== AD episode start") -> "ad"
        s.contains("deck pull") && s.contains("held back") -> "holderdrop"
        s.contains("=== REVIVED") -> "revive"
        s.contains("OUT OF LIVES ->") -> "lives"
        s.contains("=== STOP") -> "stop"
        s.contains("WIN -> ") -> "win"
        s.contains("COLOUR REPAIR") -> "colour"
        else -> null
    }

    @Synchronized private fun armIncident(tag: String) {
        val now = System.currentTimeMillis()
        if (now - (lastIncident[tag] ?: 0L) < 20_000) return
        lastIncident[tag] = now
        if (armedTag == null) armedTag = tag
    }

    /** explicit incident (e.g. from a place that doesn't log one of the trigger lines) */
    fun incident(tag: String) = armIncident(tag)

    /**
     * Every grabbed frame goes through here (cheap: a strided 1/2 copy, JPEG on the logging thread). Returns the frame id, which the trace
     * and the incident files use, so a replay can match them.
     */
    fun feed(img: Img): Long {
        val sw = img.w / 2; val sh = img.h / 2
        val px = IntArray(sw * sh)
        for (y in 0 until sh) { val row = y * 2 * img.w; for (x in 0 until sw) px[y * sw + x] = img.px[row + x * 2] }
        val small: Small
        val tag: String?; val pre: List<Small>; val toAppend: List<Incident>
        synchronized(this) {
            small = Small(++frameSeq, System.currentTimeMillis(), null)
            ctx.frame = small.id
            ring.addLast(small); while (ring.size > RING) ring.removeFirst()
            tag = armedTag; armedTag = null
            pre = if (tag != null) ring.toList() else emptyList()
            toAppend = open.filter { it.left > 0 }.onEach { it.left-- }
            open.removeAll { it.left <= 0 }
        }
        // compress on the logging thread (the bot's thread only made the strided copy)
        io.execute {
            try {
                val bmp = Bitmap.createBitmap(px, sw, sh, Bitmap.Config.ARGB_8888)
                val bo = java.io.ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 85, bo); bmp.recycle()
                small.jpg = bo.toByteArray()
            } catch (_: Throwable) {}
        }
        val c = app ?: return small.id
        for (inc in toAppend) io.execute { writeSmall(inc.dir, small, "post") }
        if (tag != null) {
            val ts = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())
            val root = File(c.filesDir, "incidents")
            val dir = File(root, "${ts}_$tag")
            synchronized(this) { open += Incident(tag, dir, AFTER) }
            val full = img.px; val fw = img.w; val fh = img.h; val fid = small.id
            val tail = synchronized(this) { lines.takeLast(400).joinToString("\n") }
            io.execute {
                try {
                    dir.mkdirs()
                    for (f in pre) writeSmall(dir, f, if (f.id == fid) "event" else "pre")
                    val bmp = Bitmap.createBitmap(full, fw, fh, Bitmap.Config.ARGB_8888)
                    FileOutputStream(File(dir, "f%06d_full.jpg".format(fid))).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                    bmp.recycle()
                    File(dir, "log_tail.txt").writeText(tail)
                    root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.dropLast(MAX_INCIDENTS)?.forEach { it.deleteRecursively() }
                } catch (e: Throwable) { add("incident save failed: $e") }
            }
        }
        return small.id
    }

    private fun writeSmall(dir: File, f: Small, kind: String) {
        try {
            val b = f.jpg ?: return            // runs on the io thread after the frame's own compression task
            dir.mkdirs()
            val name = "f%06d_%s_%s.jpg".format(f.id, SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date(f.t)), kind)
            File(dir, name).writeBytes(b)
        } catch (_: Throwable) {}
    }

    fun saveFrame(ctx: Context, img: Img, tag: String, text: String) {
        val i: Int; val ts: String
        synchronized(this) { i = frameIdx++ % KEEP; ts = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date()) }
        val px = img.px; val w = img.w; val h = img.h
        val fid = frameSeq
        val where = this.ctx.tag()
        io.execute {
            try {
                val dir = File(ctx.cacheDir, "frames").apply { mkdirs() }
                dir.listFiles()?.filter { it.name.startsWith("f%02d_".format(i)) }?.forEach { it.delete() }
                val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
                val small = Bitmap.createScaledBitmap(bmp, w / 3, h / 3, true)
                FileOutputStream(File(dir, "f%02d_%s_%s.jpg".format(i, ts, tag))).use { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                File(dir, "f%02d_%s_%s.txt".format(i, ts, tag)).writeText("frameId=$fid $where\n$text")
                bmp.recycle(); small.recycle()
            } catch (e: Throwable) { add("saveFrame failed: $e") }
        }
    }

    private const val README = """JellyBot debug export (log format v2.32)

log.txt        last ~12000 lines of the log, ALL levels (also in compact mode)
logs/          the whole session log (rotating 8 MB files); in compact mode without DEBUG lines
trace/         JSON lines: one per analysed frame (replay) + one per event ("ev": ...)
events.txt     every structured event of the session (EV lines), the quickest overview
incidents/     ~4 s before / ~2 s after an Out of Space, mismatch, dead tap, ... (half-scale JPEG, full-res event frame, log tail)
frames/        last 60 decision frames (1/3 scale) with the analysis text
levelmem.json  stored deck memory per level; lessons.json: cross-level weights; device.txt: version, device, settings

Line format:  HH:mm:ss.SSS L [L18#3 d42] message      (first line of a block: level letter, level#attempt, decision id)
              HH:mm:ss.SSS L | detail                  (continuation lines of the same block)
Levels: D = analysis / search details, I = decisions and state changes, W = faults / anomalies / losses, E = errors.
"(repeated Nx more within Ts: ...)" = a one-line message that was repeated N more times (not written each time).
"(board ascii unchanged since ...)" = the board is the same as in the last printed copy.

Events (EV TYPE key=value ...):
  LEVEL_START   level, attempt, cubes, colours, deck known depth, learned rules, lessons weights
  LEVEL_END     result (WIN / OOS / DEAD_END / STUCK / STOP / ABANDONED), duration, taps, cubes cleared, revives, faults
  DECISION      id, move, reason, score, hits, search stats (root moves, nodes, depth, pruned, ms), alternatives
  DIFF          state before -> after a planned tap (holder, deck front, belt, cubes) and what was expected
  LEARN         what the level memory / lessons learned from a loss or a win
  PERF          heap / native memory, step / analyze / plan timings (avg, p95, max), frames per second, log volume
  LAPSE         timelapse file written / dropped, frame source (window shot or masked projection), counts
  CLAW          Claw view reads (settled or not), what was absorbed into the level memory
"""

    /** Builds the zip (log + whole log + trace + incidents + frames + memory + current full-res screen), copies it to Downloads. */
    fun export(ctx: Context, current: Img?): File {
        // wait for pending writes and flush the open files
        val done = java.util.concurrent.CountDownLatch(1)
        io.execute { try { logSink.w?.flush(); traceSink.w?.flush() } catch (_: Throwable) {}; done.countDown() }; done.await()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val zf = File(dir, "jellybot_log_$ts.zip")
        val logText = synchronized(this) { lines.joinToString("\n") }
        val evText = synchronized(this) { events.joinToString("\n") }
        ZipOutputStream(FileOutputStream(zf)).use { z ->
            fun put(name: String, bytes: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
            fun putFile(name: String, f: File) { z.putNextEntry(ZipEntry(name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            put("README.txt", README.toByteArray())
            put("log.txt", logText.toByteArray())
            put("events.txt", evText.toByteArray())
            val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Throwable) { "?" }
            val info = "app=$ver\nlogFormat=$FORMAT mode=${if (compact) "compact" else "full"}\ndevice=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT}\n" +
                "session=$session frames=$frameSeq bytesWritten=$bytesWritten repeatsSuppressed=$suppressedRepeats debugLinesNotWritten=$linesDropped\n" +
                "prefs=${ctx.getSharedPreferences("cfg", 0).all}\n"
            put("device.txt", info.toByteArray())
            for (d in listOf("logs", "trace")) File(ctx.filesDir, d).listFiles()?.sortedBy { it.name }?.forEach { putFile("$d/${it.name}", it) }
            File(ctx.filesDir, "incidents").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { d ->
                d.listFiles()?.sortedBy { it.name }?.forEach { putFile("incidents/${d.name}/${it.name}", it) }
            }
            File(ctx.cacheDir, "frames").listFiles()?.sortedBy { it.name.substring(4) }?.forEach { f -> putFile("frames/${f.name}", f) }
            for ((file, pref) in listOf("levelmem.json" to "levelmem2", "lessons.json" to "lessons")) {
                val o = org.json.JSONObject()
                for ((k, v) in ctx.getSharedPreferences(pref, 0).all) o.put(k, v.toString())
                put(file, o.toString(1).toByteArray())
            }
            if (current != null) {
                val bmp = Bitmap.createBitmap(current.px, current.w, current.h, Bitmap.Config.ARGB_8888)
                z.putNextEntry(ZipEntry("screen_now.png")); bmp.compress(Bitmap.CompressFormat.PNG, 100, z); z.closeEntry()
                bmp.recycle()
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, zf.name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) ctx.contentResolver.openOutputStream(uri)?.use { out -> zf.inputStream().use { it.copyTo(out) } }
            } catch (e: Throwable) { add("download copy failed: $e") }
        }
        return zf
    }

    /** Opens the Android share sheet for the zip (works from an Activity or a Service). */
    fun share(ctx: Context, f: File) {
        val uri = FileProvider.getUriForFile(ctx, "com.mujie.jellybot.files", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, "JellyBot 除錯記錄 ${f.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, "分享記錄給 Claude").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
