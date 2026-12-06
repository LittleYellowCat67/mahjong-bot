package tw.mj.bot

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager

class CaptureService : Service() {
    companion object {
        @Volatile var instance: CaptureService? = null
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        /**
         * v2.6：最後一次螢幕擷取停止的時間（System.currentTimeMillis）。bot 用它在 log／懸浮按鈕上告訴使用者：
         * 12/05 23:06 vivo 的「已遮擋隱私應用程式」把螢幕共用停掉後，bot 默默改用較慢的無障礙截圖、也不再錄影，
         * 使用者完全不知道。
         */
        @Volatile var stoppedAt = 0L
    }

    // v2.6：主執行緒（onStartCommand、onDestroy）和擷取執行緒（onStop）都會讀寫
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var display: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    private val thread = HandlerThread("cap").apply { start() }
    private var last: Img? = null
    var width = 0; private set
    var height = 0; private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v2.6：整段包起來。Android 14 以上同一份授權只能用一次、建立虛擬螢幕也可能被拒（SecurityException），
        // 舊版在主執行緒丟出例外會讓整個 App 程序結束。
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("cap", "螢幕擷取", NotificationManager.IMPORTANCE_LOW))
            val n = Notification.Builder(this, "cap").setContentTitle("MahjongBot 擷取中")
                .setSmallIcon(android.R.drawable.ic_menu_camera).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(1, n)

            val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
            @Suppress("DEPRECATION") val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
            if (code != Activity.RESULT_OK || data == null) { stopSelf(); return START_NOT_STICKY }
            stopCapture()
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val mp = mpm.getMediaProjection(code, data) ?: run { stopSelf(); return START_NOT_STICKY }
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // v2.6：只處理「目前這一份」擷取的停止。舊版再按一次「開始螢幕擷取」時，舊擷取的 onStop 晚一點才在這條
                    // 執行緒跑，會把剛建立的新擷取也關掉並把 instance 清成 null（12/05 23:06:22 連續兩行 projection stopped）。
                    try {
                        if (projection !== mp) { BotLog.add("projection stopped (old one, ignored)"); return }
                        BotLog.add("projection stopped（螢幕擷取被系統或使用者停止）")
                        stoppedAt = System.currentTimeMillis()
                        stopCapture()
                        if (instance === this@CaptureService) instance = null
                    } catch (t: Throwable) { BotLog.add("projection stop handling failed: $t") }
                }
            }, Handler(thread.looper))

            val wm = getSystemService(WindowManager::class.java)
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            width = dm.widthPixels; height = dm.heightPixels
            val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            r.setOnImageAvailableListener({ onFrame(it) }, Handler(thread.looper))
            reader = r
            display = mp.createVirtualDisplay("mahjongbot", width, height, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, Handler(thread.looper))
            instance = this
            stoppedAt = 0L
            BotLog.add("capture started ${width}x$height")
        } catch (t: Throwable) {
            BotLog.add("capture failed to start: $t")
            try { stopCapture() } catch (_: Throwable) {}
            instance = null
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private val lock = Any()
    private var buf: android.graphics.Bitmap? = null
    private var frameW = 0; private var frameH = 0
    private var frameSeq = 0L; private var imgSeq = -1L
    private var lastConvertNs = 0L

    /** in-level recorder (created on demand by the bot) */
    @Volatile var recorder: Recorder? = null

    /**
     * Frame pump: keep a recent full-screen copy for quick, repeatable board analysis.
     * Keeps the latest frame in a bitmap for the bot, and feeds the recorder while it is active.
     */
    private fun onFrame(r: ImageReader) {
        val image = try { r.acquireLatestImage() } catch (e: Throwable) { null } ?: return
        try {
            val now = System.nanoTime()
            val rec = recorder
            val wantRec = rec != null && rec.active
            if (now - lastConvertNs < (if (wantRec) 40_000_000L else 80_000_000L)) return
            lastConvertNs = now
            val plane = image.planes[0]
            val w = image.width; val h = image.height
            val strideW = plane.rowStride / plane.pixelStride
            synchronized(lock) {
                var bmp = buf
                if (bmp == null || bmp.width != strideW || bmp.height != h) {
                    bmp?.recycle()
                    bmp = android.graphics.Bitmap.createBitmap(strideW, h, android.graphics.Bitmap.Config.ARGB_8888)
                    buf = bmp
                }
                plane.buffer.rewind()
                bmp!!.copyPixelsFromBuffer(plane.buffer)
                frameW = w; frameH = h; frameSeq++
                // v1.79: re-check under the lock: detachRecorder() may have taken it away (finish() is releasing its surface)
                if (wantRec && recorder === rec) rec!!.frame(bmp, w, h)
            }
        } catch (e: Throwable) {
            BotLog.add("frame failed: $e")
        } finally { image.close() }
    }

    /** Latest screen frame as ARGB pixels. */
    fun grab(): Img? = synchronized(lock) {
        val bmp = buf ?: return last
        if (imgSeq == frameSeq && last != null) return last
        if (frameW <= 0 || frameH <= 0 || bmp.isRecycled) return last
        val px = IntArray(frameW * frameH)
        bmp.getPixels(px, 0, frameW, 0, 0, frameW, frameH)
        imgSeq = frameSeq
        last = Img(frameW, frameH, px)
        last
    }

    fun startRecorder(): Boolean {
        if (recorder != null) return true
        if (width == 0) return false
        // v2.7：先試全解析度；編碼器不接受（少數機型的硬體編碼器尺寸限制）就退回一半
        return try { recorder = Recorder(this, width, height); true } catch (e: Throwable) {
            BotLog.add("recorder full-res failed: $e → half resolution")
            try { recorder = Recorder(this, width, height, half = true); true } catch (e2: Throwable) { BotLog.add("recorder failed to start: $e2"); false }
        }
    }

    /** take the recorder away right now (no more frames go into it); finish it later, off the main thread */
    fun detachRecorder(): Recorder? { val r = recorder ?: return null; synchronized(lock) { recorder = null }; return r }

    fun stopRecorder(save: Boolean = true, tag: String? = null): String? {
        val r = recorder ?: return null
        synchronized(lock) { recorder = null }
        return r.finish(save, tag)
    }

    /**
     * v2.6：錄影在背景執行緒收尾。舊版直接在呼叫的執行緒結束錄影（最多等 5 秒）：在 onStop 是擷取執行緒、
     * 在 onDestroy 是主執行緒 —— 主執行緒卡 5 秒可能被判定沒有回應。
     */
    private fun finishRecorderAsync() {
        val r = detachRecorder() ?: return
        Thread({
            try { r.finish(true, "capture_stopped") } catch (t: Throwable) { BotLog.add("recorder finish failed: $t") }
        }, "rec-finish").start()
    }

    private fun stopCapture() {
        try { finishRecorderAsync() } catch (_: Throwable) {}
        val p = projection
        projection = null        // 先清掉：下面 stop() 觸發的 onStop 會看到「不是目前這一份」而略過
        try { display?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { p?.stop() } catch (_: Throwable) {}
        synchronized(lock) {
            display = null; reader = null; last = null
            try { buf?.recycle() } catch (_: Throwable) {}
            buf = null; frameW = 0; frameH = 0
        }
    }

    override fun onDestroy() {
        try { stopCapture() } catch (_: Throwable) {}
        instance = null
        thread.quitSafely()
        super.onDestroy()
    }
}
