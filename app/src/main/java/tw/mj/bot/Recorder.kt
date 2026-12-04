package tw.mj.bot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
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
 * v2.1（使用者 12/04）：改成 [SPEEDUP] 倍縮時，以截圖拼成 — 每 [SAMPLE_NS]（0.2 秒）只取一張螢幕擷取畫面，
 * 時間軸壓縮 5 倍 → 影片 25 fps、長度約為實際的 1/5。剪接規則與 JellyBot 相同（只錄關卡畫面；廣告、彈窗、過場剪掉；
 * 結束時裁到最後一張關卡畫面；輸掉的那局刪除，過關和手動停止保留），這些都以「實際時間」計算，縮時只在寫檔時套用。
 */
class Recorder(private val ctx: Context, srcW: Int, srcH: Int) {
    private val outW = (srcW / 2) and -2
    private val outH = (srcH / 2) and -2
    private val file = File(ctx.cacheDir, "rec_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val surface: Surface
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var track = -1
    private var muxStarted = false
    private val drain: Thread
    @Volatile private var ending = false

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
        /** 縮時倍數：影片時間 = 實際時間 / SPEEDUP */
        const val SPEEDUP = 5
        /** 截圖間隔（實際時間）：0.2 秒一張 → 5 倍縮時後 25 fps */
        const val SAMPLE_NS = 200_000_000L
    }

    init {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            // 編碼器看到的是「實際時間」的 5 fps：每秒 2 Mbit = 每張約 50 KB（縮時後影片約 10 Mbps）
            setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, (1_000_000_000L * SPEEDUP / SAMPLE_NS).toInt())
            // 關鍵影格間隔以實際時間計：10 秒 = 縮時後每 2 秒一張
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2 * SPEEDUP)
        }
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
        drain = Thread({ drainLoop() }, "rec-drain").apply { start() }
        BotLog.add("recorder: started ${outW}x$outH -> ${file.name}")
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

    /** v1.90: [start, end) µs windows whose samples are thrown away (a pause recognised a moment too late) */
    private val drops = ArrayList<LongArray>()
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

    /** Draw one captured frame (called from the capture thread). v2.1: only one screenshot per [SAMPLE_NS] is kept. */
    fun frame(bmp: Bitmap, srcW: Int, srcH: Int) {
        if (!active || ending) return
        val now = System.nanoTime()
        if (now - lastFrameNs < SAMPLE_NS) return
        lastFrameNs = now
        try {
            val c = try { surface.lockHardwareCanvas() } catch (e: Throwable) { surface.lockCanvas(null) }
            c.drawBitmap(bmp, Rect(0, 0, srcW, srcH), Rect(0, 0, outW, outH), null)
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

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val idx = try { codec.dequeueOutputBuffer(info, 100_000) } catch (e: Throwable) { break }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start(); muxStarted = true }
                idx >= 0 -> {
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
        pts = (pts - firstPtsUs) / SPEEDUP          // v2.1：5 倍縮時（剪接已在實際時間上完成）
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
        if (endNs > 0) cutUs = endNs / 1000 + 100_000L      // keep 0.1 s after the last in-level frame
        ending = true
        try { codec.signalEndOfInputStream() } catch (_: Throwable) {}
        drain.join(5000)
        try { codec.stop() } catch (_: Throwable) {}
        try { codec.release() } catch (_: Throwable) {}
        try { surface.release() } catch (_: Throwable) {}
        try { if (muxStarted) muxer.stop() } catch (_: Throwable) {}
        try { muxer.release() } catch (_: Throwable) {}
        if (!muxStarted || frames == 0) { file.delete(); BotLog.add("recorder: nothing recorded"); return null }
        if (!save) { file.delete(); BotLog.add("recorder: attempt lost – video deleted (${lastPtsUs / 1_000_000}s, ${SPEEDUP}x)"); return null }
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
        BotLog.add("recorder: saved $name (${frames} screenshots, ${lastPtsUs / 1_000_000}s video = ~${lastPtsUs * SPEEDUP / 1_000_000}s real, ${SPEEDUP}x time-lapse)")
        return name
    }
}
