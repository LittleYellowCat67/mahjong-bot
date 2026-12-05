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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class BotService : AccessibilityService() {

    @Volatile private var running = false
    /** v2.0：每次按 ▶ 都是新的一代；舊的迴圈發現代數不同就結束（舊版快速 ■▶ 會讓兩個迴圈同時點擊）。 */
    private val loopGen = AtomicInteger(0)
    private var btn: TextView? = null
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var ads: AdCloser
    private fun prefs() = getSharedPreferences("cfg", 0)

    override fun onServiceConnected() {
        Logger.init(this)
        ads = AdCloser(this)
        loadBank()
        addOverlay()
    }

    private fun loadBank() {
        try {
            assets.open("tiles.bin").use { TileBank.load(it) }
            Logger.log("圖庫：內建 ${TileBank.bankClasses} 種牌（v${BuildInfo.VERSION}）")
        } catch (e: Throwable) {
            // 沒有內建圖庫仍可運作：所有牌面都會走線上學習（舊版行為，但不會串接合併）
            Logger.log("圖庫載入失敗：$e → 只用線上學習")
        }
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
        loopGen.incrementAndGet()
        btn?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        exec.shutdownNow()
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
            loopGen.incrementAndGet()
            setBtn("▶")
            Logger.log("=== 手動停止")
            setRecording(false)
            finishRecording(true, "stop")
        } else {
            running = true
            val gen = loopGen.incrementAndGet()
            setBtn("■")
            Logger.log("===== 開始 ===== v${BuildInfo.VERSION}")
            Thread({
                runCatching { loop(gen) }.onFailure {
                    Logger.log("例外：" + it.stackTraceToString())
                    toast("例外：${it.javaClass.simpleName}: ${it.message}")
                }
                if (loopGen.get() == gen) { running = false; setBtn("▶") }
            }, "bot-loop-$gen").start()
        }
    }

    private fun stop(reason: String) {
        Logger.log("=== 停止：$reason")
        running = false
        loopGen.incrementAndGet()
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

    /** 全螢幕畫面：有開螢幕擷取（MediaProjection）就用它，沒有就用無障礙截圖。 */
    private fun fullImg(): Img? {
        CaptureService.instance?.grab()?.let { return it }
        val b = capture() ?: return null
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val img = Img(b.width, b.height, px)
        b.recycle()
        return img
    }

    /** 縮放到寬 720 的分析畫面與換算回螢幕座標的倍率。v2.0：全程用 Img，不再建立兩份 Bitmap。 */
    private class Shot(val img: Img, val k: Float)

    private fun shoot(): Shot? {
        val full = fullImg() ?: return null
        val small = full.scaledToWidth(Vision.W)
        return Shot(small, full.w.toFloat() / Vision.W)
    }

    /** 畫面縮圖指紋，用來判斷動畫是否結束（托盤 + 盤面範圍）。 */
    private fun signature(img: Img): IntArray {
        val out = ArrayList<Int>()
        var y = 140
        while (y < img.h - 180) {
            var x = 8
            while (x < img.w) {
                val c = img.px[y * img.w + x]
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
        // 720 寬基準：Restart 的安全中心；綠色 Revive 位於上方約 y=930。
        if (!tap(360f * k, 1090f * k)) Logger.log("Out of space：Restart 手勢未送達，下一輪重試")
        Thread.sleep(3000)
    }

    /** 上一次點擊的內容，下一輪用新畫面核對結果。 */
    private class LastTap(val tile: Tile, val type: Int, val status: Status, val trayBefore: List<Int>, val trayN: Int, val step: Int)

    /** 多重集合差：a 有、b 沒有的元素 */
    private fun minus(a: List<Int>, b: List<Int>): List<Int> { val r = a.toMutableList(); for (x in b) r.remove(x); return r }

    // ---------- 主迴圈 ----------
    // 每輪：截圖 → 畫面沒在動才分析 → 辨識 → 規劃 → 點一張 → 下一輪核對結果。

    private fun loop(gen: Int) {
        var step = 0
        var failShots = 0
        var idle = 0
        var unstable = 0
        var restarts = 0
        var prevSig: IntArray? = null
        val black = ArrayList<Tile>()
        var lastCount = -1
        var last: LastTap? = null
        var trayModel: MutableList<Int>? = null   // null = 不確定，改用畫面判讀（托盤清空後開始記錄）
        var pairs = 0
        var rechecks = 0          // 連續「重新辨識」次數（不算進重開）
        var deadStreak = 0        // 連續「規則上沒有安全的步」次數
        var deadSig: IntArray? = null
        var sinceProgress = 0     // 距離上一次成功點擊的分析輪數（防呆：卡住太久才重開）

        var lastLevelTiles = 99
        var lastFgWarn = 0L

        fun resetLevelState() {
            black.clear(); lastCount = -1; last = null
            trayModel = ArrayList(); pairs = 0; rechecks = 0; deadStreak = 0; deadSig = null; sinceProgress = 0
            prevSig = null
            Recognizer.reset()
        }

        while (running && loopGen.get() == gen) {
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
                    prevSig = null; last = null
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
            val sig = signature(s.img)
            val ps = prevSig
            prevSig = sig
            if (ps == null || (sigDiff(ps, sig) > 4f && unstable < 6)) {
                unstable++
                continue
            }
            unstable = 0

            val t0 = System.currentTimeMillis()
            val a = Vision.analyze(s.img)
            val tAnalyze = System.currentTimeMillis() - t0
            val trayN = a.tray.size

            // 失敗彈窗的四張縮小示意牌曾被當成盤面，造成 bot 點到彈窗內部並把
            // 示意牌加進黑名單。正常盤面不會有這個 unit，因此先於任何盤面邏輯處理。
            if (a.looksLikeOutOfSpace) {
                Logger.log("偵測到 Out of space 示意牌：牌=${a.tiles.size} unit=${a.unit} → Restart" +
                    (last?.let { "（上一步：${it.status} ${TileBank.name(it.type)}）" } ?: ""))
                restartOutOfSpace(s.k)
                resetLevelState()
                continue
            }

            val t1 = System.currentTimeMillis()
            val rf = Recognizer.recognize(a)
            val tRec = System.currentTimeMillis() - t1

            if (a.tiles.size != lastCount) black.clear()
            lastCount = a.tiles.size

            // ---- 核對上一次點擊的結果
            val lt = last
            if (lt != null) {
                val stillThere = a.tiles.indices.any { a.tiles[it].near(lt.tile) && (rf.type[it] == lt.type || lt.type < 0) }
                if (stillThere && trayN == lt.trayN) {
                    black.add(lt.tile)
                    Logger.log("  結果：上一張沒反應，標記鎖住 ${lt.tile}")
                } else {
                    val matched = lt.status == Status.MATCH
                    val expectN = if (matched) lt.trayN - 1 else lt.trayN + 1
                    val m = trayModel
                    when {
                        trayN == expectN -> {
                            if (m != null && lt.type >= 0) {
                                if (matched) { m.remove(lt.type); pairs++ } else m.add(lt.type)
                            } else if (lt.type < 0) trayModel = null   // 探測放入的未知牌：改用畫面判讀
                            sinceProgress = 0
                            Logger.log("  結果：成功，托盤=${trayModel?.joinToString(",", "[", "]") { TileBank.name(it) } ?: "?"}，已消 $pairs 對")
                        }
                        matched && trayN == lt.trayN + 1 -> {
                            // 以為同種、遊戲卻沒有消除：辨識錯誤（舊版 4 筒=5 筒、同色花合併就是這種情形）
                            Logger.log("  辨識錯誤：預期 ${TileBank.name(lt.type)} 與托盤配對，托盤卻多了一張 → 改用畫面判讀托盤")
                            trayModel = null
                        }
                        !matched && trayN == lt.trayN - 1 -> {
                            // 遊戲把它和托盤中某一張消掉了：視覺上當成不同種，遊戲規則上是同一種
                            val now = rf.tray.map { if (it.sure) TileBank.canonical(it.cls) else -1 }
                            val gone = minus(lt.trayBefore, now).filter { it >= 0 }
                            if (lt.type >= 0 && gone.size == 1 && TileBank.confirmSame(lt.type, gone[0]))
                                Logger.log("  遊戲確認同種：${TileBank.name(lt.type)} ≡ ${TileBank.name(gone[0])}（之後視為同一種）")
                            else Logger.log("  結果：意外配對（${TileBank.name(lt.type)} 和托盤 ${gone.joinToString(",") { TileBank.name(it) }}）→ 改用畫面判讀托盤")
                            pairs++; sinceProgress = 0
                            trayModel = null
                        }
                        else -> {
                            Logger.log("  結果：托盤 ${lt.trayN}→$trayN 張（預期 $expectN）→ 改用畫面判讀托盤")
                            trayModel = null
                        }
                    }
                }
            }
            last = null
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
                    Logger.saveFrame(step, s.img)
                    Logger.log("#$step 非關卡畫面，等待中")
                }
                idle++
                setBtn("■ 等待")
                continue
            }
            if (idle > 0) {
                idle = 0; setBtn("■")
                val wasWin = lastLevelTiles <= 4
                if (wasWin) restarts = 0              // 重開上限是「每一關」20 次，不是整段執行累計
                resetLevelState()
                trayModel = if (trayN == 0) ArrayList() else null
                Logger.log("回到關卡畫面（托盤 $trayN 張）" + if (wasWin) "，新關卡" else "")
            }

            // 關卡畫面：這是遊戲本體（記下遊戲的 activity），開始／繼續錄影
            ads.markGame()
            lastGameNs = System.nanoTime()
            lastLevelTiles = a.tiles.size
            setRecording(true)

            step++
            val t2 = System.currentTimeMillis()
            val plan = try {
                Planner.plan(rf, black, trayModel, rechecks)
            } catch (e: Throwable) {
                // 規劃器本身出錯：記錄下來重試，絕不當成死局
                Logger.log("規劃例外：" + e.stackTraceToString().take(1500))
                Plan(Status.RECHECK, null, -1, "規劃例外，重新截圖", "")
            }
            val tPlan = System.currentTimeMillis() - t2
            Logger.saveFrame(step, s.img)
            Logger.log("#$step 牌=${a.tiles.size} 托盤=$trayN unit=${a.unit} 分析=${tAnalyze}ms 辨識=${tRec}ms 規劃=${tPlan}ms 截圖=frames/%05d.jpg".format(step))
            Logger.log(plan.detail)
            Logger.log("  → [${plan.status}] ${plan.why}" + (plan.tile?.let { " 點(${it.l},${it.t}) 螢幕座標(${(it.cx * s.k).toInt()},${(it.cy * s.k).toInt()})" } ?: ""))

            val pick = plan.tile
            if (pick == null) {
                sinceProgress++
                when (plan.status) {
                    Status.RECHECK -> {
                        rechecks++; deadStreak = 0
                        prevSig = null           // 下一輪一定重新截兩張圖
                    }
                    Status.NO_SAFE_MOVE, Status.NO_TILES -> {
                        // 必須在「畫面沒有變化」的兩次獨立分析都得到同樣結論，才相信這是規則上的死局
                        val ds = deadSig
                        deadStreak = if (ds != null && sigDiff(ds, sig) < 3f) deadStreak + 1 else 1
                        deadSig = sig
                        prevSig = null
                    }
                    else -> {}
                }
                val stuckTooLong = sinceProgress >= 25
                if (deadStreak >= 2 || stuckTooLong) {
                    if (restarts >= 20) { stop("已重開 20 次仍卡住"); break }
                    restarts++
                    Logger.log("  ${if (deadStreak >= 2) "確認沒有安全的步" else "連續 $sinceProgress 輪沒有進展"}：托盤=${plan.tray.joinToString(",", "[", "]") { TileBank.name(it) }}，本局已消 $pairs 對，第 $restarts 次重開")
                    restart(s.k)
                    resetLevelState()
                }
                continue
            }
            deadStreak = 0
            if (!tap(pick.cx * s.k, pick.cy * s.k)) {
                // 觸控／系統手勢可能取消 dispatchGesture。下一輪不把它算成一次選牌，
                // 也不會污染托盤模型或把正常牌列進黑名單。
                Logger.log("  點擊未送達，保留盤面等待重試")
                prevSig = null
                continue
            }
            rechecks = 0
            last = LastTap(pick, plan.type, plan.status, plan.tray, trayN, step)
            prevSig = null
            Thread.sleep(500)
        }
    }
}
