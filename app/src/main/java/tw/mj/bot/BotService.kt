package tw.mj.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BotService : AccessibilityService() {

    @Volatile private var running = false
    private var worker: Thread? = null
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

    private fun addOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val v = TextView(this).apply {
            text = "▶"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            setPadding(28, 10, 28, 10)
            setOnClickListener { toggle() }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 16; y = 20
        }
        wm.addView(v, lp)
        btn = v
    }

    private fun setBtn(s: String) = main.post { btn?.text = s }

    private fun toggle() {
        if (running) {
            running = false
            setBtn("▶")
            Logger.log("手動停止")
        } else {
            running = true
            setBtn("■")
            Logger.log("===== 開始 =====")
            worker = Thread { runCatching { loop() }.onFailure {
                    Logger.log("例外：" + it.stackTraceToString())
                    toast("例外：${it.javaClass.simpleName}: ${it.message}")
                }
                running = false; setBtn("▶") }.also { it.start() }
        }
    }

    private fun stop(reason: String) {
        Logger.log("停止：$reason")
        running = false
        toast("停止：$reason")
    }

    private fun toast(s: String) = main.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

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

    private class Shot(val a: Analysis, val small: Bitmap, val k: Float)

    private fun shoot(): Shot? {
        val full = capture() ?: return null
        val sc = Vision.W.toFloat() / full.width
        val small = Bitmap.createScaledBitmap(full, Vision.W, (full.height * sc).toInt(), true)
        if (small !== full) full.recycle()  // 同尺寸時 createScaledBitmap 會回傳同一個物件
        return Shot(Vision.analyze(small), small, 1f / sc)
    }

    // ---------- 主迴圈 ----------
    // 每一輪只點一張牌：點完等動畫，下一輪再看結果（成對的第二張由「配托盤」接手）。

    private fun loop() {
        var step = 0
        var stuck = 0
        var failShots = 0
        var idle = 0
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
            val a = s.a
            val trayN = a.tray.size

            // 盤面牌數變了 → 之前標記的鎖住可能已解開
            if (a.tiles.size != lastCount) black.clear()
            lastCount = a.tiles.size

            // 上一輪點的牌沒被拿走、托盤也沒變 → 其實是鎖住的
            val lt = lastTap
            if (lt != null && trayN == lastTray && a.tiles.any { it.near(lt) }) {
                black.add(lt)
                Logger.log("  上一張沒反應，標記鎖住 (${lt.cx},${lt.cy})")
            }
            lastTap = null

            // 不在關卡畫面（過關、廣告、選單）：不亂點，每 2 秒存一張圖方便之後分析
            if (a.tiles.isEmpty() && trayN == 0) {
                if (idle % 6 == 0) {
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
            val free = a.tiles.filter { t -> t.free && black.none { it.near(t) } }
            var pick: Tile? = null
            var why = ""

            // 1. 托盤裡的單張 → 點盤面上一樣的
            for (slot in a.tray) {
                val m = free.minByOrNull { Vision.dist(it.feat, slot.feat) } ?: continue
                val d = Vision.dist(m.feat, slot.feat)
                if (d < Vision.MATCH) { pick = m; why = "配托盤第${slot.index + 1}格 d=%.1f".format(d); break }
            }
            // 2. 盤面上兩張都能點 → 先點其中一張（托盤至少要留 2 格）
            if (pick == null && trayN <= 2) {
                var best = Float.MAX_VALUE
                for (i in free.indices) for (j in i + 1 until free.size) {
                    val d = Vision.dist(free[i].feat, free[j].feat)
                    if (d < Vision.MATCH && d < best) { best = d; pick = free[i] }
                }
                if (pick != null) why = "成對 d=%.1f".format(best)
            }
            // 3. 沒有成對 → 放單張
            if (pick == null && free.isNotEmpty() && trayN <= 2) {
                val withTwin = free.firstOrNull { f ->
                    a.tiles.any { o -> o !== f && Vision.dist(o.feat, f.feat) < Vision.MATCH }
                }
                if (withTwin != null) {
                    pick = withTwin; why = "單張（另一半看得到）"
                } else if (trayN <= 1) {
                    fun score(f: Tile) = a.tiles.count { o -> o !== f && o.covered && overlaps(f, o) }
                    val p = free.maxByOrNull { score(it) }!!
                    pick = p; why = "單張（壓住 ${score(p)} 張）"
                }
            }

            Logger.saveFrame(step, s.small)
            Logger.log("  牌：" + a.tiles.joinToString(" ") { t ->
                val st = when { t.covered -> "壓"; t.sideLocked -> "夾"; black.any { it.near(t) } -> "鎖"; else -> "可" }
                "$st(${t.l},${t.t})"
            } + (pick?.let { " 點(${it.l},${it.t})" } ?: ""))
            Logger.log("#$step 牌=${a.tiles.size} 可點=${free.size} 托盤=$trayN unit=${a.unit} → ${if (pick == null) "無動作" else why}")

            if (pick == null) {
                if (++stuck >= 5) { stop("找不到安全的步（托盤=$trayN）"); break }
                continue
            }
            stuck = 0
            tap(pick.cx * s.k, pick.cy * s.k)
            lastTap = pick
            lastTray = trayN
            Thread.sleep(900)
        }
    }

    private fun overlaps(a: Tile, b: Tile) =
        a.l < b.r && b.l < a.r && a.t < b.b && b.t < a.b

    private fun annotate(src: Bitmap, a: Analysis, black: List<Tile>, t1: Tile?): Bitmap {
        val b = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(b)
        val p = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 4f }
        for (t in a.tiles) {
            p.color = when {
                t.covered -> Color.RED
                t.sideLocked -> 0xFFFFA000.toInt()
                black.any { it.near(t) } -> Color.BLUE
                else -> Color.GREEN
            }
            c.drawRect(t.l.toFloat(), t.t.toFloat(), t.r.toFloat(), t.b.toFloat(), p)
        }
        p.color = Color.MAGENTA
        for (s in a.tray) {
            val x0 = 190f + 85f * s.index
            c.drawRect(x0, 152f, x0 + 85f, 262f, p)
        }
        val f = Paint().apply { color = Color.YELLOW; style = Paint.Style.FILL }
        t1?.let { c.drawCircle(it.cx.toFloat(), it.cy.toFloat(), 16f, f) }
        return b
    }
}
