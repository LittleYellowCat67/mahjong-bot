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
import android.view.WindowManager.LayoutParams
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class BotService : AccessibilityService() {

    @Volatile private var running = false
    private var btn: TextView? = null
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var ads: AdCloser
    private fun prefs() = getSharedPreferences("cfg", 0)

    override fun onServiceConnected() {
        Logger.init(this)
        ads = AdCloser(this)
        addOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && ::ads.isInitialized) {
            val p = event.packageName?.toString() ?: return
            ads.onWindow(p, event.className?.toString() ?: "", System.currentTimeMillis())
        }
    }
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
            flags = flags or LayoutParams.FLAG_KEEP_SCREEN_ON
            gravity = Gravity.TOP or Gravity.START
            // 預設放在下方「洗牌」和「提示」按鈕中間：bot 不會點那裡，也不在廣告四個角落（不會擋住廣告的關閉鈕）
            x = (resources.displayMetrics.widthPixels * 0.33f).toInt()
            y = (resources.displayMetrics.heightPixels * 0.915f).toInt()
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
            Logger.log("=== 手動停止")
            setRecording(false)
            finishRecording(true, "stop")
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
        Logger.log("=== 停止：$reason")
        running = false
        setRecording(false)
        finishRecording(true, "stop")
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

    /** 回傳手勢是否由系統完成；取消的手勢絕不能當成已點到牌。 */
    private fun tap(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { completed = true; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { Logger.log("手勢被取消 ($x,$y)"); latch.countDown() }
        }, null)
        return latch.await(2, TimeUnit.SECONDS) && completed
    }

    // ---------- 錄影（沿用 JellyBot 規則：只錄關卡畫面；廣告、彈窗、過場剪掉；輸掉的那局刪除，過關和手動停止保留） ----------

    @Volatile private var lastGameNs = 0L
    private var recWarned = false

    private fun setRecording(on: Boolean) {
        val cap = CaptureService.instance
        if (cap == null) {
            if (on && prefs().getBoolean("record", true) && !recWarned) { recWarned = true; Logger.log("錄影：沒有開啟螢幕擷取（App 裡按「開始螢幕擷取」），這次不錄") }
            return
        }
        if (!prefs().getBoolean("record", true)) { if (cap.recorder != null) finishRecording(true, null); return }
        if (on && running && cap.recorder == null) cap.startRecorder()
        cap.recorder?.setActive(on && running)
    }

    /**
     * JellyBot 的錄影器可以回溯移除剛開始淡入的廣告／結算畫面；只呼叫
     * setActive(false) 會留下辨識前那一小段。本 bot 沒有 Jelly 的 Screen enum，
     * 因此在已知不是關卡的三個入口統一使用這個方法。
     */
    private fun pauseRecordingFrom(ns: Long) {
        CaptureService.instance?.recorder?.pauseFrom(ns)
        setRecording(false)
    }

    private fun finishRecording(save: Boolean, tag: String?) {
        val cap = CaptureService.instance ?: return
        val r = cap.detachRecorder() ?: return
        val end = lastGameNs
        Thread {
            val name = try { r.finish(save, tag, end) } catch (e: Throwable) { Logger.log("錄影：存檔失敗 $e"); null }
            if (name != null) toast("錄影已存：$name")
        }.start()
    }

    /** 畫面來源：有開螢幕擷取（MediaProjection）就用它，沒有就用無障礙截圖。 */
    private fun grabFull(): Bitmap? {
        val cap = CaptureService.instance
        if (cap != null) {
            val img = cap.grab() ?: return null
            return Bitmap.createBitmap(img.px, img.w, img.h, Bitmap.Config.ARGB_8888)
        }
        return capture()
    }

    private fun fullImg(): Img? {
        CaptureService.instance?.grab()?.let { return it }
        val b = capture() ?: return null
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val img = Img(b.width, b.height, px)
        b.recycle()
        return img
    }

    private class Shot(val small: Bitmap, val k: Float)

    private fun shoot(): Shot? {
        val full = grabFull() ?: return null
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
        Logger.log("=== 重新開始本關")
        setRecording(false)
        finishRecording(false, "lost")   // 輸掉的那局：刪除影片（規則照舊）
        tap(668f * k, 110f * k)
        Thread.sleep(1200)
        tap(565f * k, 1307f * k)
        Thread.sleep(3000)
    }

    /**
     * Vita 的 Out of space 彈窗內也有四張「托盤示意牌」。它們縮小到 unit 約 77，
     * 不是盤面（正常盤面約 105~108）；不能把這四張再送進規劃器。依使用者設定，
     * 一律按下方 Restart，絕不碰綠色 Revive。
     */
    private fun restartOutOfSpace(k: Float) {
        Logger.log("=== OUT OF SPACE：按 Restart（不按 Revive）")
        pauseRecordingFrom(lastGameNs)
        finishRecording(false, "lost")
        // 720 寬基準。實機彈窗的 Restart 黃色按鈕約落在 y=965..1075，中心是
        // (360,1020)；舊座標 y=1090 已落在按鈕下方，因此看似偵測到彈窗卻無法重開。
        // 綠色 Revive 中心約 y=870，這個位置有足夠安全距離。
        if (!tap(360f * k, 1020f * k)) Logger.log("Out of space：Restart 手勢未送達，下一輪重試")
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
        var lastType = -1
        var lastTray = -1
        var trayModel: MutableList<Int>? = null   // null = 不確定，改用畫面判讀（托盤清空後開始記錄）
        var pairs = 0

        var lastLevelTiles = 99
        var lastFgWarn = 0L

        while (running) {
            Thread.sleep(350)

            // ---- 廣告／商店（沿用 JellyBot 的 AdCloser）：一定在遊戲邏輯之前
            val tNow = System.currentTimeMillis()
            if (prefs().getBoolean("adClose", true)) {
                val ctx = ads.context(tNow)
                if (ctx != AdCloser.Ctx.NONE) {
                    pauseRecordingFrom(System.nanoTime() - 300_000_000L)
                    val img = fullImg()
                    val d = ads.step(ctx, img, tNow) { x, y -> tap(x.toFloat(), y.toFloat()) }
                    if (d < 0) { stop(ads.lastNote); break }
                    setBtn("■ 廣告")
                    prevSig = null; lastTap = null
                    Thread.sleep(d)
                    continue
                } else if (ads.inEpisode()) {
                    ads.endEpisode("game in front: ${ads.fgCls.substringAfterLast('.')}")
                    setBtn("■")
                }
            }
            // 前景不是遊戲（例如你切到別的 App）：什麼都不點
            if (ads.gamePkg.isNotEmpty() && ads.fgPkg.isNotEmpty() && ads.fgPkg != ads.gamePkg) {
                if (tNow - lastFgWarn > 10_000) { lastFgWarn = tNow; Logger.log("前景是 ${ads.fgPkg}，不是遊戲 → 等待") }
                pauseRecordingFrom(System.nanoTime() - 300_000_000L)
                setBtn("■ 等待")
                prevSig = null
                Thread.sleep(700)
                continue
            }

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

            val t0 = System.currentTimeMillis()
            val a = Vision.analyze(s.small)
            val tAnalyze = System.currentTimeMillis() - t0
            val trayN = a.tray.size

            // 失敗彈窗的四張縮小示意牌曾被當成盤面，造成 bot 點到彈窗內部並把
            // 示意牌加進黑名單。正常盤面不會有這個 unit，因此先於任何盤面邏輯處理。
            if (a.tiles.size in 3..5 && a.unit < 90f) {
                Logger.log("偵測到 Out of space 示意牌：牌=${a.tiles.size} unit=${a.unit} → Restart")
                s.small.recycle()
                restartOutOfSpace(s.k)
                black.clear(); lastCount = -1; lastTap = null; lastType = -1; lastTray = -1
                trayModel = ArrayList(); pairs = 0; noMove = 0; prevSig = null
                continue
            }

            if (a.tiles.size != lastCount) black.clear()
            lastCount = a.tiles.size
            val lt = lastTap
            if (lt != null) {
                val gone = a.tiles.none { it.near(lt) }
                if (!gone && trayN == lastTray) {
                    black.add(lt)
                    Logger.log("  結果：上一張沒反應，標記鎖住 (${lt.l},${lt.t})")
                } else {
                    // 更新托盤記錄。只有牌種是已確認的圖庫類別時，才預測托盤會
                    // 增加或消掉；未知取樣牌不拿來污染托盤模型。
                    val m = trayModel
                    val before = m?.toList()
                    var predictedPair = false
                    if (m != null && lastType >= 0) {
                        val idx = m.indexOf(lastType)
                        if (idx >= 0) { m.removeAt(idx); pairs++; predictedPair = true } else m.add(lastType)
                    }
                    if (m != null && m.size != trayN) {
                        if (predictedPair) pairs--
                        Logger.log("  結果：托盤預測 ${before} → ${m}，畫面卻是 $trayN 張；類別不可信，改用畫面判讀")
                        // 已確認牌卻讓托盤數量和預測不同，代表視覺類別很可能把
                        // 不同圖案合併了。清空本局圖庫，比帶著錯誤 #0 繼續塞牌安全。
                        if (lastType >= 0) {
                            Planner.resetLibrary()
                            Logger.log("  圖庫驗證失敗：已清空，重新以兩幀確認學習")
                        }
                        trayModel = null
                    } else Logger.log("  結果：成功，托盤=${trayModel ?: "?"}，已消 $pairs 對")
                }
            }
            lastTap = null
            if (trayN == 0 && trayModel == null) trayModel = ArrayList()   // 托盤空了就能重新記錄

            // 不在關卡畫面（過關、輸了、廣告、選單）：不亂點，每 2 秒存一張圖
            if (a.tiles.isEmpty() && trayN == 0) {
                pauseRecordingFrom(lastGameNs)
                if (idle == 0 && lastLevelTiles <= 4) {
                    Logger.log("=== 過關？（離開關卡前只剩 $lastLevelTiles 張牌）")
                    finishRecording(true, "win")
                }
                if (idle % 4 == 0) {
                    step++
                    Logger.saveFrame(step, s.small)
                    Logger.log("#$step 非關卡畫面，等待中")
                } else s.small.recycle()
                idle++
                setBtn("■ 等待")
                continue
            }
            if (idle > 0) {
                idle = 0; black.clear(); setBtn("■")
                trayModel = if (trayN == 0) ArrayList() else null
                Logger.log("回到關卡畫面（托盤 $trayN 張）")
            }

            // 關卡畫面：這是遊戲本體（記下遊戲的 activity），開始／繼續錄影
            ads.markGame()
            lastGameNs = System.nanoTime()
            lastLevelTiles = a.tiles.size
            setRecording(true)

            step++
            val t1 = System.currentTimeMillis()
            val plan = Planner.plan(a, black, trayModel)
            val tPlan = System.currentTimeMillis() - t1
            Logger.saveFrame(step, s.small)
            Logger.log("#$step 牌=${a.tiles.size} 托盤=$trayN unit=${a.unit} 分析=${tAnalyze}ms 規劃=${tPlan}ms 截圖=frames/%05d.jpg".format(step))
            Logger.log(plan.detail)
            Logger.log("  → ${plan.why}" + (plan.tile?.let { " 點(${it.l},${it.t}) 螢幕座標(${(it.cx * s.k).toInt()},${(it.cy * s.k).toInt()})" } ?: ""))

            val pick = plan.tile
            if (pick == null) {
                if (++noMove >= 3) {
                    if (restarts >= 20) { stop("已重開 20 次仍卡住"); break }
                    restarts++
                    Logger.log("  卡住：托盤=${trayModel ?: "?"}，本局已消 $pairs 對，第 $restarts 次重開")
                    restart(s.k)
                    // 每次重開都是新局；前一局沒反應的座標絕不能沿用。
                    black.clear(); lastCount = -1; lastTap = null; lastType = -1; lastTray = -1
                    trayModel = ArrayList(); pairs = 0
                    noMove = 0
                    prevSig = null
                }
                continue
            }
            noMove = 0
            if (!tap(pick.cx * s.k, pick.cy * s.k)) {
                // 觸控／系統手勢可能取消 dispatchGesture。下一輪不把它算成一次選牌，
                // 也不會污染托盤模型或把正常牌列進黑名單。
                Logger.log("  點擊未送達，保留盤面等待重試")
                prevSig = null
                continue
            }
            lastTap = pick
            lastType = plan.type
            lastTray = trayN
            prevSig = null
            Thread.sleep(500)
        }
    }
}
