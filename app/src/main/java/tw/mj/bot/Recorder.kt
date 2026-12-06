package tw.mj.bot

import android.content.ContentValues
import android.content.Context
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
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-level screen recorder. Frames are drawn onto a hardware H.264 encoder surface only while
 * recording is "active" (inside a level). Time spent paused (menus, popups, win screens) is cut out
 * by shifting timestamps, so the result is ONE continuous, already-stitched MP4 per session.
 * Saved to Movies/MahjongBot when finished.
 *
 * v2.1（使用者 12/04）：改成縮時，以截圖拼成。剪接規則與 JellyBot 相同（只錄關卡畫面；廣告、彈窗、過場剪掉；
 * 結束時裁到最後一張關卡畫面；輸掉的那局刪除，過關和手動停止保留），這些都以「實際時間」計算，縮時只在寫檔時套用。
 *
 * v2.3（使用者 12/05「倍速改成填值 1～100」）：倍速 [speedup] 由設定頁填寫（1 = 原速，100 = 100 倍），開始錄影時讀取。
 * 影片固定約 25 fps：每 [sampleNs] = 倍速 × 40 ms 取一張螢幕擷取畫面（5 倍 = 0.2 秒一張，和 v2.1 相同）；
 * 位元率依「每張約 50 KB」換算（5 倍 = 2 Mbit/s 實際時間，和 v2.1 相同），倍速很低時最多 4 Mbit/s。
 */
/**
 * v2.7：錄影時疊上去的東西（BotService 提供）。螢幕擷取會連懸浮視窗一起錄進去：控制列要抹掉，資訊面板換成每一張
 * 都重畫的清楚版本（不再是半透明視窗疊在壓縮過的畫面上、文字糊掉）。座標是實際螢幕座標，[screenW] 用來換算。
 */
class RecOverlay(val masks: List<IntArray>, val lines: List<String>, val x: Int, val y: Int, val screenW: Int)

class Recorder(private val ctx: Context, srcW: Int, srcH: Int, half: Boolean = false) {
    /** 縮時倍數：影片時間 = 實際時間 / speedup（設定頁填的值，1~100） */
    val speedup: Int = clampSpeed(ctx.getSharedPreferences("cfg", 0).getInt(SPEED_KEY, DEFAULT_SPEED))
    /** 截圖間隔（實際時間）：倍速 × 40 ms → 縮時後 25 fps */
    private val sampleNs: Long = speedup * 40_000_000L
    // v2.7：全解析度（720×1600）。舊版縮成一半（360×800），牌面細節和文字都糊掉；編碼器不支援時才退回一半
    private val outW = (if (half) srcW / 2 else srcW) and -2
    private val outH = (if (half) srcH / 2 else srcH) and -2
    private val file = File(ctx.cacheDir, "rec_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val surface: Surface
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var track = -1
    private var muxStarted = false
    private val drain: Thread
    @Volatile private var ending = false
    /** v2.6：drain 執行緒已結束 */
    @Volatile private var drainDone = false
    /** v2.6：同一個錄影只結束一次（擷取停止、bot 停止可能同時呼叫） */
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    /** v1.90: [start, end) µs windows whose samples are thrown away (a pause recognised a moment too late)
     *  （v2.6：移到 init 之前宣告：drain 執行緒在建構子裡就啟動了） */
    private val drops = ArrayList<LongArray>()

    // pause bookkeeping (System.nanoTime)
    @Volatile var active = false; private set
    private var pausedAt = System.nanoTime()
    private var totalPausedNs = 0L
    /** (time of resume, total paused before it) — a frame at time t is shifted by the entry with the latest resume <= t */
    private val shifts = ArrayList<Pair<Long, Long>>()
    private var lastFrameNs = 0L
    private var firstPtsUs = -1L
    private var lastPtsUs = -1L
    var frames = 0; private set

    // v1.61: encoded samples are held back ~2 s before they go into the file, so that finish() can cut the end
    // exactly at the last in-level frame (the WIN / Out of Space screen is only recognised a moment later)
    private class Sample(val data: ByteArray, val flags: Int, val origUs: Long)
    private val pending = ArrayDeque<Sample>()
    private val HOLD_US = 2_000_000L
    /** set by finish(): samples captured after this (System.nanoTime µs) are dropped; Long.MAX = keep all */
    @Volatile private var cutUs = Long.MAX_VALUE

    companion object {
        /** 設定鍵：錄影倍速（1~100） */
        const val SPEED_KEY = "recSpeed"
        const val DEFAULT_SPEED = 5
        const val MIN_SPEED = 1
        const val MAX_SPEED = 100
        fun clampSpeed(v: Int) = v.coerceIn(MIN_SPEED, MAX_SPEED)
        /** v2.7：疊加層提供者（BotService 設定；null = 不疊） */
        @Volatile var overlay: (() -> RecOverlay?)? = null

    }

    private val panelBg = Paint().apply { color = 0xA0000000.toInt(); isAntiAlias = true }
    private val panelText = Paint().apply {
        color = Color.WHITE; isAntiAlias = true
        typeface = Typeface.MONOSPACE
        setShadowLayer(2f, 1f, 1f, Color.BLACK)
    }
    private val maskPaint = Paint()
    private val FILTER = Paint().apply { isFilterBitmap = true }

    /** 疊加：抹掉懸浮視窗（用旁邊的顏色填滿）、畫上清楚的資訊面板 */
    private fun drawOverlay(c: Canvas, bmp: Bitmap, srcW: Int, srcH: Int) {
        val ov = try { overlay?.invoke() } catch (_: Throwable) { null } ?: return
        val toSrc = srcW.toFloat() / ov.screenW.coerceAtLeast(1)
        val sx = outW.toFloat() / srcW; val sy = outH.toFloat() / srcH
        for (m in ov.masks) {
            val x0 = (m[0] * toSrc).toInt(); val y0 = (m[1] * toSrc).toInt(); val x1 = (m[2] * toSrc).toInt(); val y1 = (m[3] * toSrc).toInt()
            // 取遮罩上方（或下方）一點的顏色：多半是遊戲的底色
            val px = ((x0 + x1) / 2).coerceIn(0, srcW - 1)
            val py = (if (y0 - 6 >= 0) y0 - 6 else y1 + 6).coerceIn(0, srcH - 1)
            maskPaint.color = try { bmp.getPixel(px, py) or 0xFF000000.toInt() } catch (_: Throwable) { Color.BLACK }
            c.drawRect(x0 * sx, y0 * sy, x1 * sx, y1 * sy, maskPaint)
        }
        if (ov.lines.isEmpty()) return
        val size = outW * 0.026f
        panelText.textSize = size
        val pad = size * 0.4f
        val lineH = size * 1.25f
        val w = ov.lines.maxOf { panelText.measureText(it) } + pad * 2
        val h = lineH * ov.lines.size + pad * 2
        val x = ov.x * toSrc * sx; val y = ov.y * toSrc * sy
        c.drawRoundRect(RectF(x, y, x + w, y + h), size * 0.4f, size * 0.4f, panelBg)
        for ((i, l) in ov.lines.withIndex()) c.drawText(l, x + pad, y + pad + lineH * i + size, panelText)
    }

    init {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            // 編碼器看到的是「實際時間」的 25/倍速 fps：每張約 50 KB（5 倍 = 每秒 2 Mbit，縮時後影片約 10 Mbps）
            setInteger(MediaFormat.KEY_BIT_RATE, RecMath.bitrate(speedup, outW * outH))
            // 和 v2.1 相同：填縮時後的 25 fps（1e9 × 倍速 / 截圖間隔）
            setInteger(MediaFormat.KEY_FRAME_RATE, (1_000_000_000L * speedup / sampleNs).toInt())
            // 關鍵影格間隔以實際時間計：2 × 倍速 秒 = 縮時後每 2 秒一張
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2 * speedup)
        }
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
        drain = Thread({ drainLoop() }, "rec-drain").apply { start() }
        BotLog.add("recorder: started ${outW}x$outH -> ${file.name} (${speedup}x time-lapse, 1 screenshot / ${sampleNs / 1_000_000} ms)")
    }

    @Synchronized fun setActive(on: Boolean) {
        if (on == active) return
        val now = System.nanoTime()
        if (on) {
            totalPausedNs += now - pausedAt; shifts += now to totalPausedNs
            if (drops.isNotEmpty() && drops.last()[1] == Long.MAX_VALUE) drops.last()[1] = now / 1000
        }
        else pausedAt = now
        active = on
    }

    /**
     * v1.90 (user 12/01: pauses / Claw peeks must be cut): the pause menu was recognised only after it started to fade in.
     * Stop recording as if it had stopped at [ns] (System.nanoTime): the frames from then on are dropped and the time
     * gap is removed from the video.
     */
    fun pauseFrom(ns: Long) {
        val from: Long
        synchronized(this) {
            if (!active) return
            from = maxOf(ns, lastResumeNs())
            active = false; pausedAt = from
            drops += longArrayOf(from / 1000, Long.MAX_VALUE)
        }
        // (taken without the recorder lock: the drain thread holds pending while write() asks the recorder lock)
        synchronized(pending) { pending.removeAll { it.origUs >= from / 1000 } }
    }
    private fun lastResumeNs() = shifts.lastOrNull()?.first ?: 0L
    @Synchronized private fun dropped(us: Long) = drops.any { us >= it[0] && us < it[1] }

    /** Draw one captured frame (called from the capture thread). v2.1: only one screenshot per [sampleNs] is kept. */
    fun frame(bmp: Bitmap, srcW: Int, srcH: Int) {
        if (!active || ending) return
        val now = System.nanoTime()
        if (now - lastFrameNs < sampleNs) return
        lastFrameNs = now
        try {
            val c = try { surface.lockHardwareCanvas() } catch (e: Throwable) { surface.lockCanvas(null) }
            c.drawBitmap(bmp, Rect(0, 0, srcW, srcH), Rect(0, 0, outW, outH), FILTER)
            drawOverlay(c, bmp, srcW, srcH)
            surface.unlockCanvasAndPost(c)
            frames++
        } catch (e: Throwable) { BotLog.add("recorder frame failed: $e") }
    }

    @Synchronized private fun shiftFor(ptsUs: Long): Long {
        val tNs = ptsUs * 1000
        var sh = 0L
        for ((resume, paused) in shifts) if (resume <= tNs + 5_000_000L) sh = paused
        return sh / 1000
    }

    /**
     * v2.6：整個迴圈包在 try/catch 裡。這是獨立的執行緒（rec-drain）：舊版 muxer.addTrack／start、getOutputBuffer、
     * releaseOutputBuffer 丟出的例外沒有人接住，會讓整個 App 程序結束；finish() 等 5 秒後就釋放編碼器，
     * 若這裡還在用它，就會丟出 IllegalStateException。
     */
    private fun drainLoop() {
        try { drainInner() } catch (t: Throwable) { BotLog.add("recorder: drain stopped: $t") }
        finally { drainDone = true }
    }

    private fun drainInner() {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val idx = try { codec.dequeueOutputBuffer(info, 100_000) } catch (e: Throwable) { break }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxStarted) {
                        try { track = muxer.addTrack(codec.outputFormat); muxer.start(); muxStarted = true }
                        catch (e: Throwable) { BotLog.add("recorder: muxer start failed: $e"); break }
                    }
                }
                idx >= 0 -> {
                    try {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && info.size > 0 && muxStarted && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val data = ByteArray(info.size); buf.get(data)
                            val newest = info.presentationTimeUs
                            val drop = dropped(newest)
                            synchronized(pending) {
                                if (!drop) pending.addLast(Sample(data, info.flags, newest))
                                // write what is old enough that no cut can reach it any more
                                while (pending.isNotEmpty() && pending.first().origUs < newest - HOLD_US) write(pending.removeFirst())
                            }
                        }
                        codec.releaseOutputBuffer(idx, false)
                    } catch (e: IllegalStateException) { break }      // 編碼器已被停止／釋放
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                idx == MediaCodec.INFO_TRY_AGAIN_LATER && ending -> {}
            }
        }
        // end of stream: everything up to the cut goes in, the rest (after the level ended) is dropped
        var dropped = 0
        synchronized(pending) { while (pending.isNotEmpty()) { val s = pending.removeFirst(); if (s.origUs <= cutUs) write(s) else dropped++ } }
        if (dropped > 0) BotLog.add("recorder: cut $dropped frame(s) after the last in-level frame")
    }

    private val outInfo = MediaCodec.BufferInfo()
    private fun write(s: Sample) {
        var pts = s.origUs - shiftFor(s.origUs)
        if (firstPtsUs < 0) firstPtsUs = pts
        pts = (pts - firstPtsUs) / speedup          // 縮時（剪接已在實際時間上完成）
        if (pts <= lastPtsUs) pts = lastPtsUs + 1000
        lastPtsUs = pts
        outInfo.set(0, s.data.size, pts, s.flags)
        try { muxer.writeSampleData(track, java.nio.ByteBuffer.wrap(s.data), outInfo) } catch (e: Throwable) { BotLog.add("recorder write failed: $e") }
    }

    /**
     * Finish the file and copy it to Movies/MahjongBot. Returns the display name or null.
     * v1.61: [save] = false throws the attempt away (a lost attempt); [tag] goes into the name (e.g. "L22_win").
     */
    fun finish(save: Boolean = true, tag: String? = null, endNs: Long = 0L): String? {
        if (!finished.compareAndSet(false, true)) return null
        if (endNs > 0) cutUs = endNs / 1000 + 100_000L      // keep 0.1 s after the last in-level frame
        ending = true
        try { codec.signalEndOfInputStream() } catch (_: Throwable) {}
        try { drain.join(5000) } catch (_: InterruptedException) {}
        if (!drainDone) BotLog.add("recorder: encoder did not finish within 5 s – stopping it anyway")
        try { codec.stop() } catch (_: Throwable) {}
        // v2.6：先等 drain 執行緒真的結束，再停 muxer（舊版可能在它還在寫入時就 stop/release）
        try { drain.join(1500) } catch (_: InterruptedException) {}
        try { codec.release() } catch (_: Throwable) {}
        try { surface.release() } catch (_: Throwable) {}
        try { if (muxStarted) muxer.stop() } catch (_: Throwable) {}
        try { muxer.release() } catch (_: Throwable) {}
        if (!muxStarted || frames == 0) { file.delete(); BotLog.add("recorder: nothing recorded"); return null }
        if (!save) { file.delete(); BotLog.add("recorder: attempt lost – video deleted (${lastPtsUs / 1_000_000}s, ${speedup}x)"); return null }
        val base = "MahjongBot_" + (if (tag != null) "${tag}_" else "") + file.name.removePrefix("rec_")
        var name: String? = file.name
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, base)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MahjongBot")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    name = "Movies/MahjongBot/$base"
                }
                file.delete()
            } catch (e: Throwable) { BotLog.add("recorder: save failed: $e") }
        }
        BotLog.add("recorder: saved $name (${frames} screenshots, ${lastPtsUs / 1_000_000}s video = ~${lastPtsUs * speedup / 1_000_000}s real, ${speedup}x time-lapse)")
        return name
    }
}
