package tw.mj.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class BotService : AccessibilityService() {

    @Volatile private var running = false
    private var btn: TextView? = null
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        Logger.init(this)
        addOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        running = false
        btn?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        super.onDestroy()
    }

    // ---------- 可拖動的開關按鈕 ----------

    private fun addOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val v = TextView(this).apply {
            text = "▶"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            setPadding(28, 10, 28, 10)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 10
            y = (resources.displayMetrics.heightPixels * 0.105f).toInt()   // 托盤左邊的空地
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > 20 || abs(dy) > 20)) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        wm.updateViewLayout(v, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) toggle()
            }
            true
        }
        wm.addView(v, lp)
        btn = v
    }

    private fun setBtn(s: String) = main.post { btn?.text = s }
    private fun toast(s: String) = main.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun toggle() {
        if (running) {
            running = false
            setBtn("▶")
            Logger.log("手動停止")
        } else {
            running = true
            setBtn("■")
            Logger.log("===== 開始 =====")
            Thread {
                runCatching { loop() }.onFailure {
                    Logger.log("例外：" + it.stackTraceToString())
                    toast("例外：${it.javaClass.simpleName}: ${it.message}")
                }
                running = false
                setBtn("▶")
            }.start()
        }
    }

    private fun stop(reason: String) {
        Logger.log("停止：$reason")
        running = false
        toast("停止：$reason")
    }

    // ---------- 截圖 / 點擊 ----------

    private fun capture(): Bitmap? {
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val hb = r.hardwareBuffer
                val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                out = hw?.copy(Bitmap.Config.ARGB_8888, false)
                hw?.recycle()
                hb.close()
                latch.countDown()
            }
            override fun onFailure(code: Int) {
                Logger.log("截圖失敗 code=$code")
                latch.countDown()
            }
        })
        latch.await(3, TimeUnit.SECONDS)
        return out
    }

    private fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
            .build()
        val latch = CountDownLatch(1)
        dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, null)
        latch.await(2, TimeUnit.SECONDS)
    }

    private class Shot(val small: Bitmap, val k: Float)

    private fun shoot(): Shot? {
        val full = capture() ?: return null
        val sc = Vision.W.toFloat() / full.width
        val small = Bitmap.createScaledBitmap(full, Vision.W, (full.height * sc).toInt(), true)
        if (small !== full) full.recycle()  // 同尺寸時 createScaledBitmap 會回傳同一個物件
        return Shot(small, 1f / sc)
    }

    /** 畫面縮圖指紋，用來判斷動畫是否結束（托盤 + 盤面範圍）。 */
    private fun signature(b: Bitmap): IntArray {
        val out = ArrayList<Int>()
        var y = 140
        while (y < b.height - 180) {
            var x = 8
            while (x < b.width) {
                val c = b.getPixel(x, y)
                out.add(((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255))
                x += 16
            }
            y += 16
        }
        return out.toIntArray()
    }

    private fun sigDiff(a: IntArray, b: IntArray): Float {
        if (a.size != b.size) return 999f
        var s = 0L
        for (i in a.indices) s += abs(a[i] - b[i])
        return s.toFloat() / a.size / 3f
    }

    /** 右上角選單 → Restart（座標以寬 720 的截圖為準）。 */
    private fun restart(k: Float) {
        Logger.log("重新開始本關")
        tap(668f * k, 110f * k)
        Thread.sleep(1200)
        tap(565f * k, 1307f * k)
        Thread.sleep(3000)
    }

    // ---------- 主迴圈 ----------
    // 每輪：截圖 → 畫面沒在動才分析 → 規劃 → 點一張 → 下一輪確認結果。

    private fun loop() {
        var step = 0
        var failShots = 0
        var idle = 0
        var noMove = 0
        var unstable = 0
        var restarts = 0
        var prevSig: IntArray? = null
        val black = ArrayList<Tile>()
        var lastCount = -1
        var lastTap: Tile? = null
        var lastTray = -1

        while (running) {
            Thread.sleep(350)
            val s = shoot()
            if (s == null) {
                if (++failShots >= 5) { stop("連續截圖失敗"); break }
                continue
            }
            failShots = 0

            // 等動畫結束：連續兩張截圖幾乎一樣才動作（最多等 6 輪）
            val sig = signature(s.small)
            val ps = prevSig
            prevSig = sig
            if (ps == null || (sigDiff(ps, sig) > 4f && unstable < 6)) {
                unstable++
                s.small.recycle()
                continue
            }
            unstable = 0

            val a = Vision.analyze(s.small)
            val trayN = a.tray.size

            if (a.tiles.size != lastCount) black.clear()
            lastCount = a.tiles.size
            val lt = lastTap
            if (lt != null && trayN == lastTray && a.tiles.any { it.near(lt) }) {
                black.add(lt)
                Logger.log("  上一張沒反應，標記鎖住 (${lt.l},${lt.t})")
            }
            lastTap = null

            // 不在關卡畫面（過關、輸了、廣告、選單）：不亂點，每 2 秒存一張圖
            if (a.tiles.isEmpty() && trayN == 0) {
                if (idle % 4 == 0) {
                    step++
                    Logger.saveFrame(step, s.small)
                    Logger.log("#$step 非關卡畫面，等待中")
                } else s.small.recycle()
                idle++
                setBtn("■ 等待")
                continue
            }
            if (idle > 0) { idle = 0; black.clear(); setBtn("■") }

            step++
            val plan = Planner.plan(a, black)
            Logger.saveFrame(step, s.small)
            Logger.log("  牌：" + a.tiles.joinToString(" ") { t ->
                val st = when { t.covered -> "壓"; t.sideLocked -> "夾"; black.any { it.near(t) } -> "鎖"; else -> "可" }
                "$st(${t.l},${t.t})"
            })
            Logger.log("#$step 牌=${a.tiles.size} 托盤=$trayN unit=${a.unit} → ${plan.why}" +
                (plan.tile?.let { " 點(${it.l},${it.t})" } ?: ""))

            val pick = plan.tile
            if (pick == null) {
                if (++noMove >= 3) {
                    if (restarts >= 20) { stop("已重開 20 次仍卡住"); break }
                    restarts++
                    restart(s.k)
                    noMove = 0
                    prevSig = null
                }
                continue
            }
            noMove = 0
            tap(pick.cx * s.k, pick.cy * s.k)
            lastTap = pick
            lastTray = trayN
            prevSig = null
            Thread.sleep(500)
        }
    }
}
