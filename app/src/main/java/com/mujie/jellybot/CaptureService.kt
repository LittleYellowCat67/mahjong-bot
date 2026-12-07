package com.mujie.jellybot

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
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val thread = HandlerThread("cap").apply { start() }
    private var last: Img? = null
    var width = 0; private set
    var height = 0; private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "螢幕擷取", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "cap").setContentTitle("JellyBot 擷取中")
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
            override fun onStop() { BotLog.add("projection stopped"); stopCapture(); instance = null }
        }, Handler(thread.looper))

        val wm = getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        width = dm.widthPixels; height = dm.heightPixels
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ onFrame(it) }, Handler(thread.looper))
        reader = r
        display = mp.createVirtualDisplay("jellybot", width, height, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, Handler(thread.looper))
        instance = this
        BotLog.add("capture started ${width}x$height")
        return START_NOT_STICKY
    }

    private val lock = Any()
    private var buf: android.graphics.Bitmap? = null
    private var frameW = 0; private var frameH = 0
    private var frameSeq = 0L; private var imgSeq = -1L
    private var lastConvertNs = 0L

    /**
     * Frame pump: runs on the capture thread for every new screen frame (rate-limited to ~12 fps).
     * Keeps the latest frame in a bitmap for the bot. v2.32: the continuous recorder is gone (the timelapse takes its
     * screenshots itself, see LapseRecorder), so the pump no longer speeds up to 25 fps while recording.
     */
    private fun onFrame(r: ImageReader) {
        val image = try { r.acquireLatestImage() } catch (e: Throwable) { null } ?: return
        try {
            val now = System.nanoTime()
            if (now - lastConvertNs < 80_000_000L) return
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
            }
        } catch (e: Throwable) {
            BotLog.add("frame failed: $e")
        } finally { image.close() }
    }

    /** Latest screen frame as ARGB pixels. */
    fun grab(): Img? = synchronized(lock) {
        val bmp = buf ?: return last
        if (imgSeq == frameSeq && last != null) return last
        val px = IntArray(frameW * frameH)
        bmp.getPixels(px, 0, frameW, 0, 0, frameW, frameH)
        imgSeq = frameSeq
        last = Img(frameW, frameH, px)
        last
    }

    private fun stopCapture() {
        try { display?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        display = null; reader = null; projection = null; last = null
    }

    override fun onDestroy() {
        stopCapture(); instance = null; thread.quitSafely(); super.onDestroy()
    }
}
