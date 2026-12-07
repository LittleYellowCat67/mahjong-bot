package com.mujie.jellybot

import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.MediaStore
import android.view.Surface
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

/**
 * v2.32 timelapse recorder — replaces Recorder (the continuous in-level video). User 12/07: "不再持續錄製一般影片".
 *
 * While a level is on screen, one screenshot every capture interval -> scaled, the bot's own windows kept out, the HUD drawn
 * -> as many output frames as [LapseTimeline] says -> H.264 MP4 at the chosen FPS. One file per attempt, saved to
 * Movies/JellyBot as JellyBot_L18_try3_WIN_<date>.mp4; a lost attempt is dropped unless "keep lost" is on (the user's
 * rule for the old videos).
 *
 * Frame source (user 12/07: "盡可能讓縮時影片只呈現遊戲畫面，不包含控制 GUI"):
 *  1. Android 14+: AccessibilityService.takeScreenshotOfWindow(game window) captures the game's own window WITHOUT any
 *     overlay on top: the control bar and the counter are never in it, shown or hidden;
 *  2. fallback (older Android, a failing or black window shot): the MediaProjection frame the bot already has, with the
 *     rectangles of our own windows painted over in the colour around them.
 * Everything heavy runs on a background-priority thread: the bot thread only checks the interval and hands over references.
 */
class LapseRecorder(private val svc: AccessibilityService, private val gamePkg: () -> String) {
    private val thread = HandlerThread("lapse", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val h = Handler(thread.looper)
    private val exec = Executor { r -> h.post(r) }

    @Volatile var settings = LapseSettings(); private set
    fun configure(s: LapseSettings) { settings = LapseSettings.sane(s) }

    // ---- state of the current attempt (lapse thread only)
    private var enc: Enc? = null
    private var tl: LapseTimeline? = null
    private var hudRef = LapseHud(30)
    private var lastSrc: Bitmap? = null
    private var lastRemain = -1
    private var level = ""; private var attempt = 0; private var startedAt = 0L
    private var nWin = 0; private var nProj = 0; private var nFail = 0
    private var failed = false

    // ---- shot pacing (bot thread)
    @Volatile private var busy = false
    @Volatile private var lastShotAt = 0L

    // ---- window shot source
    @Volatile private var winId = -1
    @Volatile private var winIdAt = 0L
    @Volatile private var winFails = 0
    @Volatile private var winBlack = 0
    @Volatile private var winOff = Build.VERSION.SDK_INT < 34
    @Volatile var source = if (Build.VERSION.SDK_INT >= 34) "window" else "projection"; private set

    /** a shot is due now (cheap; the bot thread asks before doing anything else) */
    fun due(now: Long): Boolean = settings.enabled && !failed && !busy && now - lastShotAt >= settings.intervalMs

    /**
     * An in-level frame the bot just grabbed. [img] is only read (copied on the lapse thread); [masks] are the screen
     * rectangles of our own windows (used only by the fallback source).
     */
    fun onGameFrame(img: Img, level: String, attempt: Int, remaining: Int, total: Int, masks: List<IntArray>, now: Long) {
        if (!due(now)) return
        busy = true; lastShotAt = now
        val m = masks.map { it.copyOf() }
        if (!winOff && Build.VERSION.SDK_INT >= 34) {
            val id = gameWindowId(now)
            if (id >= 0) {
                try {
                    svc.takeScreenshotOfWindow(id, exec, object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                            val hb = r.hardwareBuffer
                            var bmp: Bitmap? = null
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                                bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                hw?.recycle()
                            } catch (e: Throwable) { BotLog.w("lapse: window shot failed to convert: $e") } finally { try { hb.close() } catch (_: Throwable) {} }
                            if (bmp != null && looksBlack(bmp)) {
                                winBlack++; bmp.recycle(); bmp = null
                                if (winBlack >= 3) { winOff = true; source = "projection"; BotLog.w("lapse: falling back to the projection frame (window shots come back black 3x)") }
                            } else if (bmp != null) { winBlack = 0; winFails = 0 }
                            if (bmp != null) { nWin++; compose(bmp, level, attempt, remaining, total, now) }
                            else { nProj++; compose(fromImg(img, m), level, attempt, remaining, total, now) }
                        }
                        override fun onFailure(code: Int) {
                            winFails++; winId = -1
                            BotLog.w("lapse: window shot failed (code $code, #$winFails) -> projection frame this time")
                            if (winFails >= 3) { winOff = true; source = "projection"; BotLog.w("lapse: falling back to the projection frame for this session (window shots failed 3x)") }
                            nProj++; compose(fromImg(img, m), level, attempt, remaining, total, now)
                        }
                    })
                    return
                } catch (e: Throwable) {
                    winOff = true; source = "projection"
                    BotLog.w("lapse: falling back to the projection frame (takeScreenshotOfWindow: $e)")
                }
            }
        }
        h.post { nProj++; compose(fromImg(img, m), level, attempt, remaining, total, now) }
    }

    /** the game's application window (cached 5 s) */
    private fun gameWindowId(now: Long): Int {
        if (winId >= 0 && now - winIdAt < 5_000) return winId
        winIdAt = now
        winId = try {
            val pkg = gamePkg()
            svc.windows.firstOrNull { w -> w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.root?.packageName?.toString() == pkg }?.id ?: -1
        } catch (_: Throwable) { -1 }
        return winId
    }

    private fun looksBlack(b: Bitmap): Boolean {
        var mx = 0
        for (gy in 1..8) for (gx in 1..8) {
            val c = b.getPixel(b.width * gx / 9, b.height * gy / 9)
            mx = maxOf(mx, (c shr 16 and 255) + (c shr 8 and 255) + (c and 255))
        }
        return mx < 40
    }

    /** fallback source: a copy of the bot's frame with our own windows painted over (the colour around each one) */
    private fun fromImg(img: Img, masks: List<IntArray>): Bitmap {
        val px = img.px.copyOf()
        for (r in masks) {
            val x0 = r[0].coerceIn(0, img.w - 1); val y0 = r[1].coerceIn(0, img.h - 1)
            val x1 = r[2].coerceIn(0, img.w); val y1 = r[3].coerceIn(0, img.h)
            if (x1 <= x0 || y1 <= y0) continue
            val ring = ArrayList<Int>()
            for (x in maxOf(0, x0 - 3) until minOf(img.w, x1 + 3) step 3) { if (y0 >= 3) ring += px[(y0 - 3) * img.w + x]; if (y1 + 2 < img.h) ring += px[(y1 + 2) * img.w + x] }
            for (y in y0 until y1 step 3) { if (x0 >= 3) ring += px[y * img.w + x0 - 3]; if (x1 + 2 < img.w) ring += px[y * img.w + x1 + 2] }
            val fill = if (ring.isEmpty()) 0xFF000000.toInt() else median(ring)
            for (y in y0 until y1) java.util.Arrays.fill(px, y * img.w + x0, y * img.w + x1, fill)
        }
        return Bitmap.createBitmap(px, img.w, img.h, Bitmap.Config.ARGB_8888)
    }

    private fun median(c: List<Int>): Int {
        val r = c.map { it shr 16 and 255 }.sorted(); val g = c.map { it shr 8 and 255 }.sorted(); val b = c.map { it and 255 }.sorted()
        return (0xFF shl 24) or (r[r.size / 2] shl 16) or (g[g.size / 2] shl 8) or b[b.size / 2]
    }

    // ------------------------------------------------------------------ composing (lapse thread)
    private fun compose(src: Bitmap, level: String, attempt: Int, remaining: Int, total: Int, now: Long) {
        val t0 = System.currentTimeMillis()
        try {
            if (failed) return
            if (enc == null || this.level != level || this.attempt != attempt) { if (enc != null) finish("RESET", true); begin(src, level, attempt, total, now) }
            val e = enc ?: return
            val t = tl ?: return
            // scaled copy (kept for the event cards)
            val bg = lastSrc ?: Bitmap.createBitmap(e.w, e.h, Bitmap.Config.ARGB_8888).also { lastSrc = it }
            Canvas(bg).apply { drawColor(Color.BLACK); drawBitmap(src, null, fit(src.width, src.height, e.w, e.h), fitPaint) }
            if (remaining >= 0) lastRemain = remaining
            val n = t.onShot(now)
            val first = t.framesOut == n.toLong()
            for (k in 0 until n) e.frame { c -> drawFrame(c, bg, e, null, 0) }
            if (first) hold(LapseEvent.START)
        } catch (ex: Throwable) {
            BotLog.e("lapse: encoder error: $ex", ex); nFail++
            if (nFail >= 3) { failed = true; BotLog.w("lapse: off for this session after 3 errors") }
            try { finish("ERROR", true) } catch (_: Throwable) {}
        } finally {
            src.recycle()
            BotLog.perf.add("lapseMs", System.currentTimeMillis() - t0)
            busy = false
        }
    }

    private fun begin(src: Bitmap, level: String, attempt: Int, total: Int, now: Long) {
        val s = settings
        var w = minOf(s.width, src.width) / 16 * 16
        var hh = (w.toLong() * src.height / src.width).toInt() / 16 * 16
        val name = "JellyBot_${level.ifEmpty { "L" }}_try${attempt}_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val file = File(svc.cacheDir, "lapse_$name.mp4")
        enc = try { Enc(w, hh, s.fps, file) } catch (e1: Throwable) {
            // some encoders refuse a size: one smaller try
            w = (w * 3 / 4) / 16 * 16; hh = (hh * 3 / 4) / 16 * 16
            BotLog.w("lapse: encoder refused ${minOf(s.width, src.width)}px wide ($e1), trying ${w}x$hh")
            try { Enc(w, hh, s.fps, file) } catch (e2: Throwable) { BotLog.e("lapse: encoder failed to start: $e2"); failed = true; null }
        } ?: return
        tl = LapseTimeline(s)
        this.level = level; this.attempt = attempt; startedAt = now; nWin = 0; nProj = 0
        lastSrc?.recycle(); lastSrc = null
        hudRef = LapseHud(s.fps).also { it.start(level, attempt, total) }
        BotLog.event("LAPSE", "do" to "start", "file" to file.name, "size" to "${w}x$hh", "intervalMs" to s.intervalMs, "fps" to s.fps,
            "speed" to s.speed, "source" to source)
    }

    /** event card: the last frame with a big banner, held for holdMs of video */
    private fun hold(ev: LapseEvent, extra: String = "") {
        val e = enc ?: return; val t = tl ?: return; val bg = lastSrc ?: return
        val n = t.holdFrames()
        val txt = hudRef.bannerText(ev, extra)
        val col = when (ev) { LapseEvent.WIN -> 0xE0189040.toInt(); LapseEvent.LOSS, LapseEvent.DEADEND, LapseEvent.STUCK -> 0xE0C02828.toInt(); LapseEvent.REVIVE -> 0xE0D08010.toInt(); else -> 0xE02050C0.toInt() }
        for (k in 0 until n) e.frame { c -> drawFrame(c, bg, e, txt, col) }
        t.onHold(n)
    }

    /** an event inside the attempt (revive, …) */
    fun card(ev: LapseEvent, extra: String = "") { h.post { try { hold(ev, extra) } catch (e: Throwable) { BotLog.e("lapse: card failed: $e") } } }

    /** the attempt is over: result card, then the file is written ([keep]) or dropped */
    fun endAttempt(result: String, ev: LapseEvent?, keep: Boolean) {
        h.post {
            try { if (ev != null) hold(ev) } catch (e: Throwable) { BotLog.e("lapse: card failed: $e") }
            finish(result, keep)
        }
    }

    /** the next shot follows a menu / ad / pause: its time gap is not counted */
    fun gap() { h.post { tl?.gap() } }

    private fun finish(result: String, keep: Boolean) {
        val e = enc ?: return; val t = tl
        enc = null; tl = null
        val frames = try { e.finish() } catch (ex: Throwable) { BotLog.e("lapse: finish failed: $ex"); -1L }
        val videoS = if (frames > 0) frames.toDouble() / e.fps else 0.0
        val playS = (t?.activeSec ?: 0.0)
        var saved: String? = null
        if (frames <= 0) e.file.delete()
        else if (!keep) { e.file.delete() }
        else saved = save(e.file, e.file.name.removePrefix("lapse_").removeSuffix(".mp4").let { n ->
            // JellyBot_L18_try3_<date> -> JellyBot_L18_try3_WIN_<date>
            val i = n.lastIndexOf('_', n.lastIndexOf('_') - 1); if (i > 0) n.substring(0, i) + "_" + result + n.substring(i) else n + "_" + result
        } + ".mp4")
        BotLog.event("LAPSE", "do" to (if (saved != null) "saved" else if (frames <= 0) "empty" else "dropped"), "result" to result,
            "file" to (saved ?: e.file.name), "frames" to frames, "posted" to e.posted, "videoS" to "%.1f".format(Locale.US, videoS),
            "playS" to "%.0f".format(Locale.US, playS), "shots" to (t?.shots ?: 0), "unusedShots" to (t?.unusedShots ?: 0),
            "windowShots" to nWin, "projectionShots" to nProj, "source" to source)
        if (saved != null) BotLog.i("lapse: saved $saved (${"%.1f".format(Locale.US, videoS)} s of video for ${"%.0f".format(Locale.US, playS)} s of play)")
    }

    private fun save(f: File, name: String): String? {
        if (Build.VERSION.SDK_INT < 29) return f.absolutePath
        return try {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/JellyBot")
            }
            val uri = svc.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            svc.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            f.delete()
            "Movies/JellyBot/$name"
        } catch (e: Throwable) { BotLog.e("lapse: save failed: $e"); null }
    }

    fun release() { h.post { try { finish("STOP", true) } catch (_: Throwable) {}; thread.quitSafely() } }

    // ------------------------------------------------------------------ drawing
    private val fitPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; color = Color.WHITE; fontFeatureSettings = "tnum" }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; color = Color.BLACK; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; fontFeatureSettings = "tnum"
    }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun fit(sw: Int, sh: Int, w: Int, h: Int): Rect {
        val k = minOf(w.toFloat() / sw, h.toFloat() / sh)
        val dw = (sw * k).toInt(); val dh = (sh * k).toInt()
        return Rect((w - dw) / 2, (h - dh) / 2, (w - dw) / 2 + dw, (h - dh) / 2 + dh)
    }

    /** outlined text on a dark box; [right] = x is the right edge. Returns the box. */
    private fun label(c: Canvas, text: String, size: Float, x: Float, top: Float, right: Boolean, boxColor: Int = (LapseLayout.BOX_ALPHA shl 24) or 0x101018): RectF {
        fill.textSize = size; stroke.textSize = size; stroke.strokeWidth = size * LapseLayout.STROKE
        val tw = fill.measureText(text); val pad = size * LapseLayout.BOX_PAD
        val fm = fill.fontMetrics
        val bh = (fm.descent - fm.ascent) + pad
        val left = if (right) x - tw - 2 * pad else x
        val r = RectF(left, top, left + tw + 2 * pad, top + bh)
        box.color = boxColor; c.drawRoundRect(r, size * 0.25f, size * 0.25f, box)
        val base = top + pad / 2 - fm.ascent
        c.drawText(text, left + pad, base, stroke); c.drawText(text, left + pad, base, fill)
        return r
    }

    private fun drawFrame(c: Canvas, bg: Bitmap, e: Enc, banner: String?, bannerColor: Int) {
        val w = e.w.toFloat(); val hgt = e.h.toFloat()
        c.drawBitmap(bg, 0f, 0f, null)
        val hd = hudRef
        val frame = tl?.framesOut ?: 0L
        val m = w * LapseLayout.MARGIN
        // progress bar along the top edge (cleared share): readable at any speed, nothing to read
        val bh = w * LapseLayout.BAR_H
        box.color = 0x90000000.toInt(); c.drawRect(0f, 0f, w, bh, box)
        box.color = 0xFF30D060.toInt(); c.drawRect(0f, 0f, w * hd.progress(lastRemain), bh, box)
        // level · attempt, top-left
        if (hd.label().isNotEmpty()) label(c, hd.label(), w * LapseLayout.LABEL_SIZE, m, bh + m, false)
        // remaining cubes, top-right (same corner as the live counter); steadied (≤ 4 changes per video second)
        val shown = hd.remainingAt(frame, lastRemain)
        if (shown >= 0) label(c, "剩 $shown", w * LapseLayout.REMAIN_SIZE, w - m, bh + m, true)
        if (banner != null) {
            val size = w * LapseLayout.BANNER_SIZE
            fill.textSize = size
            val tw = fill.measureText(banner)
            label(c, banner, size, (w - tw) / 2 - size * LapseLayout.BOX_PAD, hgt * LapseLayout.BANNER_Y, false, bannerColor)
        }
    }

    // ------------------------------------------------------------------ encoder
    /** H.264 via an input Surface; samples get exact PTS frame-index × frame duration (no B-frames: output order = input) */
    private class Enc(val w: Int, val h: Int, val fps: Int, val file: File) {
        private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        private val surface: Surface
        private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var track = -1
        @Volatile private var muxStarted = false
        @Volatile var posted = 0L; private set
        @Volatile var written = 0L; private set
        private val drain: Thread

        init {
            val bitrate = (w.toLong() * h * fps * 15 / 100).coerceIn(2_000_000L, 12_000_000L).toInt()
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            try {
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                codec.start()
            } catch (e: Throwable) { try { codec.release() } catch (_: Throwable) {}; try { muxer.release() } catch (_: Throwable) {}; file.delete(); throw e }
            drain = Thread({ drainLoop() }, "lapse-drain").apply { start() }
        }

        fun frame(draw: (Canvas) -> Unit) {
            // back-pressure: never more than 4 frames queued in the encoder (bursts of held frames must not be dropped)
            var waited = 0
            while (posted - written > 4 && waited < 400) { Thread.sleep(4); waited += 4 }
            val c = try { surface.lockHardwareCanvas() } catch (e: Throwable) { surface.lockCanvas(null) }
            try { draw(c) } finally { surface.unlockCanvasAndPost(c) }
            posted++
        }

        private fun drainLoop() {
            val info = MediaCodec.BufferInfo()
            val out = MediaCodec.BufferInfo()
            val frameUs = 1_000_000L / fps
            while (true) {
                val idx = try { codec.dequeueOutputBuffer(info, 50_000) } catch (e: Throwable) { break }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start(); muxStarted = true; continue }
                if (idx < 0) continue
                val buf = codec.getOutputBuffer(idx)
                val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (buf != null && info.size > 0 && muxStarted && !config) {
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    out.set(info.offset, info.size, written * frameUs, info.flags)
                    try { muxer.writeSampleData(track, buf, out) } catch (_: Throwable) {}
                    written++
                }
                codec.releaseOutputBuffer(idx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }

        /** returns the number of frames written */
        fun finish(): Long {
            try { codec.signalEndOfInputStream() } catch (_: Throwable) {}
            drain.join(5000)
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
            try { surface.release() } catch (_: Throwable) {}
            try { if (muxStarted) muxer.stop() } catch (_: Throwable) {}
            try { muxer.release() } catch (_: Throwable) {}
            return if (muxStarted) written else 0
        }
    }
}
