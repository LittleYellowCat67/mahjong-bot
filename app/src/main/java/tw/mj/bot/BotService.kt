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
    /** v2.1 版面記憶：同一關重開後牌的位置不變，記住看不到的牌在哪（只在這次服務執行期間保留） */
    private val memory = LayoutMemory()
    /** v2.5：牌局身分＋嘗試經驗圖（只有確認同一副牌才剪枝） */
    private val experience = Experience()

    companion object {
        /**
         * 使用者設定：Out of space 一律按 Restart、不按 Revive（測試者 12/04 的「revive 沒有按下來」是打錯字，原意是 Restart）。
         * Revive 只在 App 裡勾選後才用（新的設定鍵，預設關；舊版存過的 "revive" 不沿用）。
         */
        const val REVIVE_KEY = "reviveOptIn"
        /** 勾選 Revive 時，每次嘗試最多按幾次免費 Revive（之後改按 Restart） */
        const val MAX_REVIVES = 3
        const val LEARNED_FILE = "learned_tiles.bin"
        /**
         * 同一關最多重開幾次就停（防呆）。v2.1：20 → 50。模擬器中每次嘗試的過關率約 2 成，
         * 20 次都失敗的機率約 1%，但實機若低一些就會常常停下來；過關後歸零。
         */
        const val MAX_RESTARTS = 50
        /** v2.1 動作節奏：輪詢間隔（有螢幕擷取／只有無障礙截圖）與點擊後的最短等待 */
        const val POLL_FAST_MS = 120L
        const val POLL_SLOW_MS = 350L
        const val POST_TAP_MS = 250L
    }

    override fun onServiceConnected() {
        Logger.init(this)
        ads = AdCloser(this)
        loadBank()
        IqBadge.fromPref(prefs().getInt(IqBadge.PREF_KEY, 0))
        Logger.log("IQ 加分牌：${IqBadge.describe()}")
        addOverlay()
    }

    /** v2.1：執行中學到的新牌（圖庫沒有的圖案）存在這裡，重開、換關、重新啟動都沿用 */
    private fun learnedFile() = java.io.File(filesDir, LEARNED_FILE)

    private fun loadBank() {
        try {
            // v2.1：圖庫不寫死 — App 外部檔案資料夾有 tiles.bin（用 BankBuildTool 從新的 log 重建）就用它取代內建圖庫
            val ext = getExternalFilesDir(null)?.let { java.io.File(it, "tiles.bin") }
            var src = "內建"
            if (ext != null && ext.isFile) {
                try { ext.inputStream().use { TileBank.load(it) }; src = "覆蓋檔 ${ext.path}" }
                catch (e: Throwable) { Logger.log("覆蓋圖庫讀取失敗：$e → 改用內建"); assets.open("tiles.bin").use { TileBank.load(it) } }
            } else assets.open("tiles.bin").use { TileBank.load(it) }
            Logger.log("圖庫：$src，${TileBank.bankClasses} 種牌（v${BuildInfo.VERSION}）")
        } catch (e: Throwable) {
            // 沒有內建圖庫仍可運作：所有牌面都會走線上學習（舊版行為，但不會串接合併）
            Logger.log("圖庫載入失敗：$e → 只用線上學習")
        }
        try {
            val f = learnedFile()
            if (f.isFile) Logger.log("學到的新牌：${f.inputStream().use { TileBank.loadOnline(it) }} 種（上次執行留下的）")
        } catch (e: Throwable) { Logger.log("學到的新牌讀取失敗：$e（略過，重新學）") }
    }

    /** 有變更才存；先寫暫存檔再改名，存到一半被關掉也不會留下壞檔。 */
    private fun saveLearned() {
        if (!TileBank.onlineDirty) return
        try {
            val tmp = java.io.File(filesDir, "$LEARNED_FILE.tmp")
            tmp.outputStream().use { TileBank.saveOnline(it) }
            if (!tmp.renameTo(learnedFile())) { learnedFile().delete(); tmp.renameTo(learnedFile()) }
            Logger.log("學到的新牌已存檔：${TileBank.onlineClasses} 種")
        } catch (e: Throwable) { Logger.log("學到的新牌存檔失敗：$e") }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && ::ads.isInitialized) {
            val p = event.packageName?.toString() ?: return
            ads.onWindow(p, event.className?.toString() ?: "", System.currentTimeMillis())
        }
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        saveLearned()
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
            saveLearned()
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
        saveLearned()
        running = false
        loopGen.incrementAndGet()
        setBtn("▶")   // v2.1：自動停止後按鈕要回到 ▶（舊版停在 ■，看起來像還在跑）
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

    /** v2.2：托盤格內部（x 185~530、y 155~250）＋剛點的那張牌的範圍，每 6 px 取一點（RGB 合計）。 */
    private fun focusSig(img: Img, rect: IntArray?): IntArray {
        val out = ArrayList<Int>()
        fun add(x0: Int, y0: Int, x1: Int, y1: Int) {
            var y = maxOf(0, y0)
            while (y < minOf(img.h, y1)) {
                var x = maxOf(0, x0)
                while (x < minOf(img.w, x1)) { val c = img.px[y * img.w + x]; out.add(((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)); x += 6 }
                y += 6
            }
        }
        add(185, 155, 530, 250)
        if (rect != null) add(rect[0] + 6, rect[1] + 6, rect[2] - 4, rect[3] - 4)
        return out.toIntArray()
    }

    /** v2.1：變化明顯（RGB 合計差 > 60）的取樣點數。一張牌移動約影響 50 個以上取樣點，平均差卻只有 2 左右。 */
    private fun changedSamples(a: IntArray, b: IntArray): Int {
        if (a.size != b.size) return Int.MAX_VALUE
        var n = 0
        for (i in a.indices) if (abs(a[i] - b[i]) > 60) n++
        return n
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
     * Out of space 彈窗：按鈕位置由顏色偵測（[Screens.outOfSpace]）。v2.0 固定點 (360,1090)，
     * 但 Restart 實際在 y≈957–1075，1090 落在按鈕下方 → 沒反應（測試者回報的「卡在 Out of space」）。
     * 「Skip this level」一律不碰。
     */
    private fun tapOosRestart(k: Float, b: Screens.Button?) {
        pauseRecordingFrom(lastGameNs)
        finishRecording(false, "lost")
        // 偵測不到按鈕時的後備位置：測試者截圖量到的 Restart 中心 (360, 1015)
        val x = b?.cx ?: 360; val y = b?.cy ?: 1015
        if (!tap(x * k, y * k)) Logger.log("Out of space：Restart 手勢未送達，下一輪重試")
        Thread.sleep(3000)
    }

    /** 上一次點擊的內容，下一輪用新畫面核對結果。 */
    private class LastTap(val tile: Tile, val type: Int, val status: Status, val trayBefore: List<Int>, val trayN: Int, val step: Int,
                          /** v2.2：這次配對牽涉 IQ 加分牌（點的是加分牌，或托盤裡那張是加分牌放進去的）→ 結果就是一次自動測試 */
                          val iqTest: Boolean = false,
                          /** v2.5：點擊前的狀態鍵、點的位置編號、當時其他安全候選的位置編號、托盤是否和記錄一致 */
                          val stateKey: Long = 0L, val actionId: Int = -1, val safeIds: IntArray = IntArray(0), val trayConfident: Boolean = false)

    /** 多重集合差：a 有、b 沒有的元素 */
    private fun minus(a: List<Int>, b: List<Int>): List<Int> { val r = a.toMutableList(); for (x in b) r.remove(x); return r }

    // ---------- 主迴圈 ----------
    // 每輪：截圖 → 畫面沒在動才分析 → 辨識 → 規劃 → 點一張 → 下一輪核對結果。

    private fun loop(gen: Int) {
        var step = 0
        var failShots = 0
        var idle = 0
        var unstable = 0
        var stableRun = 0                 // v2.1：連續幾次「幾乎沒變化」
        var tapFocus: IntArray? = null    // v2.2：點擊前一刻「托盤格＋被點的牌」的指紋（等它真的變了才繼續）
        var tapRect: IntArray? = null
        var prevFocus: IntArray? = null
        var tapAt = 0L
        var stepStart = 0L                // v2.1：記錄每一步的時間（log 的「間隔=…ms」）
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

        // v2.1：Out of space／Revive、過關後畫面、版面記憶
        var revivesUsed = 0          // 這次嘗試已按幾次 Revive
        var reviveFails = 0          // 按了 Revive 彈窗卻沒關（連續）
        var lastReviveAt = 0L
        var afterRevive = false      // 下一個盤面要記錄 Revive 之後的樣子
        var oosNoButtons = 0         // 看到彈窗示意牌、卻找不到按鈕的次數
        var postWin = false          // 剛過關：允許按結果畫面／首頁的主要按鈕
        var primaryTaps = 0
        var lastPrimaryTap = 0L
        var attemptStarted = false   // 版面記憶：這次嘗試的第一個盤面已登記
        val badgeTray = ArrayList<Int>()   // v2.2：托盤裡「由 IQ 加分牌放進去」的種類（緞帶進托盤後就消失了）
        // v2.5：可點、卻一直認不得的牌（位置 → 連續幾步）。Lv.6 的企鵝在 v2.4 整局都是這樣，log 裡卻看不出來
        val unknownFree = HashMap<Long, Int>()
        val unknownWarned = HashSet<Long>()
        fun iqResult(ok: Boolean) {
            if (IqBadge.same != null) return
            if (!ok) {
                // 沒消去也可能是那一次辨識錯了：要兩次不同的加分牌都沒消去才下結論（成功一次就確定）
                val fails = prefs().getInt(IqBadge.PREF_KEY + "Fails", 0) + 1
                prefs().edit().putInt(IqBadge.PREF_KEY + "Fails", fails).apply()
                Logger.log("  自動測試：IQ 加分牌這次沒有和同種牌消去（第 $fails 次；2 次才下結論）")
                if (fails < 2) return
            }
            IqBadge.same = ok
            prefs().edit().putInt(IqBadge.PREF_KEY, IqBadge.toPref()).apply()
            Logger.log(if (ok) "  ★ 自動測試結果：IQ 加分牌可以和一般的同種牌消去（已記住，之後照常配對）"
                       else "  ★ 自動測試結果：IQ 加分牌和一般的同種牌沒有消去 → 之後加分牌當成另一種，只和加分牌配（已記住）")
        }

        fun resetLevelState() {
            black.clear(); lastCount = -1; last = null; badgeTray.clear()
            trayModel = ArrayList(); pairs = 0; rechecks = 0; deadStreak = 0; deadSig = null; sinceProgress = 0
            prevSig = null
            Recognizer.reset()
            // v2.1：學到的新牌保留（重開、換關都不清掉）並存檔，下次執行沿用
            saveLearned()
            revivesUsed = 0; reviveFails = 0; afterRevive = false; oosNoButtons = 0
            attemptStarted = false
            unknownFree.clear(); unknownWarned.clear()
        }

        var consecutiveErrors = 0  // v2.1：單一輪的例外不再讓整個 bot 停止（連續 5 次才停）
        while (running && loopGen.get() == gen) {
          try {
            // v2.1：有螢幕擷取（MediaProjection）時截圖不限次數 → 輪詢間隔 120 ms；只有無障礙截圖時維持 350 ms（系統限制）
            val fast = CaptureService.instance != null
            Thread.sleep(if (fast) POLL_FAST_MS else POLL_SLOW_MS)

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

            // 等動畫結束（v2.1 加快但更嚴格）：
            //  - 點擊後先確認畫面「真的變了」（被點的牌飛走），最多等 1.5 秒；避免在動畫開始前就判讀而誤判「沒反應」。
            //  - 之後要連續 2 次（快速模式 3 張圖、約 0.25 秒）幾乎沒有變化才判讀。舊版只看全畫面平均差異，
            //    一張牌在飛的時候平均值仍很小；現在同時數「變化明顯的取樣點」。
            //  - 一直不穩定（背景動畫）時最多等約 1.8 秒就照樣判讀（和舊版的上限差不多）。
            // v2.2：log 172534 每一步都「畫面一直在變（15 輪）」— 活動關卡的背景／托盤光暈一直在動，全畫面數變化點永遠不會穩定，
            // 反而比 v2.0 慢（每步約 2.5 秒）。改成：全畫面只看平均差異（舊的條件，背景小動畫影響很小），
            // 「變化明顯的取樣點」只數托盤格內部和剛點的那張牌的位置（牌飛走、飛進托盤都在這裡）。
            val sig = signature(s.img)
            val fsig = focusSig(s.img, tapRect)
            val ps = prevSig
            val pf = prevFocus
            prevSig = sig; prevFocus = fsig
            val nowMs = System.currentTimeMillis()
            val ts = tapFocus
            if (ts != null) {
                if (changedSamples(ts, fsig) < 6 && nowMs - tapAt < 1500) { unstable++; continue }
                tapFocus = null
                if (nowMs - tapAt >= 1500) Logger.log("  點擊後 1.5 秒托盤和那張牌的位置都沒有變化")
            }
            val calm = ps != null && pf != null && sigDiff(ps, sig) <= 4f && changedSamples(pf, fsig) <= 2
            stableRun = if (calm) stableRun + 1 else 0
            val needStable = if (fast) 2 else 1
            val maxWait = if (fast) 15 else 6
            if (stableRun < needStable && unstable < maxWait) {
                unstable++
                continue
            }
            if (stableRun < needStable) Logger.log("  畫面一直在變（${unstable} 輪），照樣判讀")
            unstable = 0
            stableRun = 0

            // ---- Out of space 彈窗（v2.1）：預設按 Restart（偵測按鈕實際位置）；勾選 Revive 且有 Free 標籤時才按 Revive；絕不按 Skip this level
            val oos = Screens.outOfSpace(s.img)
            if (oos != null) {
                step++
                val fname = Logger.saveFrame(step, s.img)
                val now = System.currentTimeMillis()
                if (lastReviveAt > 0 && now - lastReviveAt < 8000) reviveFails++    // 剛按過 Revive，彈窗還在
                val useRevive = prefs().getBoolean(REVIVE_KEY, false) && oos.free && revivesUsed < MAX_REVIVES && reviveFails < 2
                Logger.log("#$step Out of space 彈窗 Revive${oos.revive} Restart${oos.restart} Free=${oos.free}(${oos.freePx}px) 截圖=$fname" +
                    (last?.let { "（上一步：${it.status} ${TileBank.name(it.type)}）" } ?: ""))
                if (useRevive) {
                    revivesUsed++
                    Logger.log("=== OUT OF SPACE：按免費 Revive（本局第 $revivesUsed 次）")
                    if (!tap(oos.revive.cx * s.k, oos.revive.cy * s.k)) Logger.log("Revive 手勢未送達，下一輪重試")
                    lastReviveAt = now
                    // Revive 會改變托盤／盤面（效果未經實機驗證）：一律改用畫面判讀，版面記憶這次嘗試停用
                    trayModel = null; black.clear(); last = null; deadStreak = 0; deadSig = null; rechecks = 0
                    sinceProgress = 0; afterRevive = true; lastCount = -1
                    memory.suspend(); experience.suspend()
                    prevSig = null
                    Thread.sleep(2500)
                } else {
                    val why = when {
                        !prefs().getBoolean(REVIVE_KEY, false) -> "依設定一律按 Restart"
                        !oos.free -> "Revive 不是免費"
                        reviveFails >= 2 -> "按 Revive 沒有反應"
                        else -> "本局已用 $revivesUsed 次 Revive"
                    }
                    if (restarts >= MAX_RESTARTS) { stop("同一關已重開 $MAX_RESTARTS 次仍未過關"); break }
                    restarts++
                    Logger.log("=== OUT OF SPACE：按 Restart（$why），本局已消 $pairs 對，第 $restarts 次重開")
                    tapOosRestart(s.k, oos.restart)
                    lastReviveAt = 0
                    resetLevelState()
                }
                continue
            }

            val t0 = System.currentTimeMillis()
            val a = Vision.analyze(s.img)
            val tAnalyze = System.currentTimeMillis() - t0
            consecutiveErrors = 0
            val trayN = a.tray.size

            // 失敗彈窗的四張縮小示意牌曾被當成盤面，造成 bot 點到彈窗內部並把
            // 示意牌加進黑名單。正常盤面不會有這個 unit，因此先於任何盤面邏輯處理。
            if (a.looksLikeOutOfSpace) {
                // 有示意牌卻找不到按鈕（動畫中、或版面不同）：先等，連續 3 次才按後備的 Restart 位置
                oosNoButtons++
                Logger.log("偵測到 Out of space 示意牌（牌=${a.tiles.size} unit=${a.unit}）但找不到按鈕，第 $oosNoButtons 次")
                if (oosNoButtons >= 3) {
                    step++
                    Logger.log("  → 按後備 Restart 位置 (360,1015) 截圖=${Logger.saveFrame(step, s.img)}")
                    tapOosRestart(s.k, null)
                    resetLevelState()
                }
                prevSig = null
                continue
            }
            oosNoButtons = 0

            val t1 = System.currentTimeMillis()
            val rf = Recognizer.recognize(a)
            val tRec = System.currentTimeMillis() - t1

            if (a.tiles.size != lastCount) black.clear()
            lastCount = a.tiles.size

            // ---- 核對上一次點擊的結果
            val lt = last
            var tapEffective = false
            var outcome: ExperiencePolicy.TapOutcome? = null
            if (lt != null) {
                val stillThere = a.tiles.indices.any { a.tiles[it].near(lt.tile) && (rf.type[it] == lt.type || lt.type < 0) }
                tapEffective = !(stillThere && trayN == lt.trayN)
                if (stillThere && trayN == lt.trayN) {
                    black.add(lt.tile)
                    outcome = ExperiencePolicy.TapOutcome.NO_RESPONSE
                    Logger.log("  結果：上一張沒反應，標記鎖住 ${lt.tile}")
                } else {
                    val matched = lt.status == Status.MATCH
                    val expectN = if (matched) lt.trayN - 1 else lt.trayN + 1
                    val m = trayModel
                    outcome = if (trayN == expectN) ExperiencePolicy.TapOutcome.SUCCESS else ExperiencePolicy.TapOutcome.UNEXPECTED
                    // v2.5 D：線上種類兩張一起被消掉 → 遊戲確認，才可以存檔、跨關沿用
                    if (matched && trayN == expectN && lt.type >= TileBank.ONLINE_BASE && TileBank.markVerified(lt.type))
                        Logger.log("  線上種類 ${TileBank.name(lt.type)} 已由遊戲確認（兩張一起消掉），之後會存檔")
                    when {
                        trayN == expectN -> {
                            if (m != null && lt.type >= 0) {
                                if (matched) { m.remove(lt.type); pairs++ } else m.add(lt.type)
                            } else if (lt.type < 0) trayModel = null   // 探測放入的未知牌：改用畫面判讀
                            if (matched) { if (lt.iqTest) iqResult(true); badgeTray.remove(lt.type) }
                            else if (lt.tile.badge && lt.type >= 0) badgeTray.add(lt.type)
                            sinceProgress = 0
                            Logger.log("  結果：成功，托盤=${trayModel?.joinToString(",", "[", "]") { TileBank.name(it) } ?: "?"}，已消 $pairs 對")
                        }
                        matched && trayN == lt.trayN + 1 -> {
                            // 以為同種、遊戲卻沒有消除：辨識錯誤（舊版 4 筒=5 筒、同色花合併就是這種情形）
                            Logger.log("  辨識錯誤：預期 ${TileBank.name(lt.type)} 與托盤配對，托盤卻多了一張 → 改用畫面判讀托盤")
                            if (lt.iqTest) iqResult(false)
                            trayModel = null; badgeTray.clear()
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
            // v2.5 B/D：只有確認成功的點擊才寫進經驗圖（沒反應不寫；托盤不一致、探測 → 低信心）
            if (lt != null && outcome != null && lt.actionId >= 0) {
                val rec = ExperiencePolicy.record(outcome, lt.status, lt.trayConfident, memory.isActive)
                if (rec != null) {
                    experience.recordTap(lt.stateKey, lt.actionId, lt.safeIds, rec)
                    Logger.log("  經驗圖：記錄這一步（${if (rec) "高信心" else "低信心：${if (outcome != ExperiencePolicy.TapOutcome.SUCCESS) "結果和預期不同" else if (lt.status == Status.PROBE) "探測不確定的牌" else "托盤和記錄不一致"}"}），軌跡 ${experience.steps} 步")
                }
            }
            last = null
            if (trayN == 0 && trayModel == null) trayModel = ArrayList()   // 托盤空了就能重新記錄
            if (trayN == 0) badgeTray.clear()

            // 不在關卡畫面（過關、輸了、廣告、選單）：不亂點，每 2 秒存一張圖
            if (a.tiles.isEmpty() && trayN == 0) {
                pauseRecordingFrom(lastGameNs)
                if (idle == 0 && lastLevelTiles <= 4) {
                    Logger.log("=== 過關？（離開關卡前只剩 $lastLevelTiles 張牌）")
                    finishRecording(true, "win")
                    postWin = true; primaryTaps = 0
                    memory.reset()                    // 下一關版面不同
                }
                // v2.1：過關後的結果畫面（Brilliant!）、Daily Victories、首頁「Level N」都只有一個主要按鈕 → 按它進下一關。
                // v2.2（測試者 12/04「level 沒有按」）：首頁的橘色「Level N」只要畫面穩定 2 輪就按，不必剛過關（例如從首頁啟動、
                // 或中途回到首頁）；綠色按鈕（結果畫面、OK）不是剛過關時要等 8 輪（約 6 秒以上）才按。
                val now = System.currentTimeMillis()
                val p = if (prefs().getBoolean("autoNext", true)) Screens.primaryButton(s.img) else null
                val allow = p != null && (postWin || (p.kind == Screens.Kind.ORANGE && idle >= 2) || (p.kind == Screens.Kind.GREEN && idle >= 8))
                if (p != null && allow && primaryTaps < 8 && now - lastPrimaryTap > 2500) {
                    step++
                    val fname = Logger.saveFrame(step, s.img)
                    primaryTaps++; lastPrimaryTap = now
                    Logger.log("#$step 非關卡畫面：按${if (p.kind == Screens.Kind.GREEN) "綠色" else "橘色"}主要按鈕 ${p.b}（第 $primaryTaps 次）截圖=$fname")
                    tap(p.b.cx * s.k, p.b.cy * s.k)
                    prevSig = null
                    idle++
                    setBtn("■ 下一關")
                    Thread.sleep(1500)
                    continue
                }
                if (idle % 4 == 0) {
                    step++
                    val fname = Logger.saveFrame(step, s.img)
                    Logger.log("#$step 非關卡畫面，等待中" + (if (p != null && !allow) "（有按鈕 ${p.b} 但不是剛過關，不按）" else if (primaryTaps >= 8) "（已按 8 次仍未進入關卡，停止自動按）" else "") + " 截圖=$fname")
                }
                idle++
                setBtn("■ 等待")
                continue
            }
            if (idle > 0) {
                idle = 0; setBtn("■")
                val wasWin = lastLevelTiles <= 4
                if (wasWin) restarts = 0              // 重開上限是「每一關」[MAX_RESTARTS] 次，不是整段執行累計
                if (wasWin) {
                    // v2.5 D：沒被遊戲確認的線上種類只在那一關用
                    val dropped = TileBank.dropUnverified()
                    if (dropped > 0) Logger.log("  換關：丟掉 $dropped 個沒被遊戲確認的線上種類（不存檔）")
                    experience.reset()
                }
                resetLevelState()
                trayModel = if (trayN == 0) ArrayList() else null
                Logger.log("回到關卡畫面（托盤 $trayN 張）" + if (wasWin) "，新關卡" else "")
            }
            postWin = false; primaryTaps = 0

            // 關卡畫面：這是遊戲本體（記下遊戲的 activity），開始／繼續錄影
            ads.markGame()
            lastGameNs = System.nanoTime()
            lastLevelTiles = a.tiles.size
            setRecording(true)

            // ---- 版面記憶：這次嘗試的第一個盤面（托盤空）登記開局位置，之後每個盤面記錄「點了誰、露出誰」
            val useMemory = prefs().getBoolean("memory", true)
            if (!attemptStarted) {
                attemptStarted = true
                if (useMemory && trayN == 0 && !afterRevive) {
                    Logger.log("  版面記憶：" + memory.startAttempt(a))
                    // v2.5 A：牌局身分（同一副牌才會套用上一次的失敗分支）
                    val fp = DealIdentity.of(a, rf)
                    val v = experience.startAttempt(fp)
                    Logger.log("  牌局身分：$v；開局 ${fp.size} 張、認得 ${fp.known} 張；${experience.summary()}")
                } else { memory.suspend(); experience.suspend() }
            } else memory.observe(a, lt?.tile, tapEffective)
            // v2.5 B/C：目前狀態、已知死邊 → 規劃前排除
            val memOn = useMemory && memory.isActive && memory.lastIds.size == a.tiles.size && !afterRevive
            val ids = if (memOn) memory.lastIds.copyOf() else IntArray(0)
            val keyTray = (trayModel ?: rf.tray.map { if (it.sure) TileBank.canonical(it.cls) else -1 }).toList()
            val stateKey = if (memOn) Experience.key(memory.removedIds, keyTray, a.trayCap) else 0L
            if (memOn) experience.observe(stateKey)
            val deadHere = if (memOn) experience.deadActions(stateKey) else emptySet()
            val guide = if (deadHere.isEmpty()) null else PlanGuide { i -> if (i < ids.size && ids[i] in deadHere) "已知失敗分支（同一副牌上次從這裡走到死局）" else null }
            if (deadHere.isNotEmpty()) Logger.log("  經驗圖：這個盤面已知 ${deadHere.size} 條失敗分支（${experience.summary()}）")
            if (afterRevive) {
                afterRevive = false
                Logger.log("  Revive 之後：牌=${a.tiles.size} 托盤=$trayN 張 托盤容量=${a.trayCap}（未經實機驗證的效果，請看這張截圖）")
            }

            step++
            val t2 = System.currentTimeMillis()
            val plan = try {
                Planner.planWithMemory(rf, black, trayModel, rechecks, if (useMemory) memory.view(a) else null, step.toLong(), guide = guide)
            } catch (e: Throwable) {
                // 規劃器本身出錯：記錄下來重試，絕不當成死局
                Logger.log("規劃例外：" + e.stackTraceToString().take(1500))
                Plan(Status.RECHECK, null, -1, "規劃例外，重新截圖", "")
            }
            val tPlan = System.currentTimeMillis() - t2
            // v2.5：可點但認不得的牌持續 5 步 → log 警告一次（它和壓在下面、夾在旁邊的牌都拿不到）
            run {
                val now = a.tiles.indices.filter { a.tiles[it].free && rf.type[it] < 0 && black.none { b -> b.near(a.tiles[it]) } }
                    .map { (a.tiles[it].l / 8).toLong() * 100_000L + a.tiles[it].t / 8 }.toSet()
                unknownFree.keys.retainAll(now)
                for (k in now) {
                    val c = (unknownFree[k] ?: 0) + 1; unknownFree[k] = c
                    if (c == 5 && unknownWarned.add(k)) {
                        val t = a.tiles.first { (it.l / 8).toLong() * 100_000L + it.t / 8 == k }
                        Logger.log("  注意：可點的牌 $t 已連續 5 步認不得（${rf.rec[a.tiles.indexOf(t)] ?: "沒有牌面"}），bot 不會點它，壓在它下面、夾在它旁邊的牌也拿不到")
                    }
                }
            }
            val fname = Logger.saveFrame(step, s.img)
            val nowStep = System.currentTimeMillis()
            val gap = if (stepStart > 0) nowStep - stepStart else 0L
            stepStart = nowStep
            Logger.log("#$step 牌=${a.tiles.size}（格點補 ${a.tiles.size - a.seeds}） 托盤=$trayN unit=${a.unit} 分析=${tAnalyze}ms 辨識=${tRec}ms 規劃=${tPlan}ms 間隔=${gap}ms 截圖=$fname")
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
                // v2.5 D：托盤和記錄不一致時多看一次再下結論（不一致不能直接當成死局）
                val need = if (plan.status == Status.NO_SAFE_MOVE) ExperiencePolicy.deadStreakNeeded(plan) else 2
                if (plan.status == Status.NO_SAFE_MOVE && deadStreak == 2 && need > 2)
                    Logger.log("  托盤（${plan.trayNote}）和記錄不一致：再看一次才判死局")
                // v2.1（只在勾選 Revive 時）：確認沒有安全的步時，故意點一張讓托盤滿出來、在彈窗按免費 Revive 繼續
                // （Revive 不是免費時彈窗上按 Restart，結果等同重開）。預設不勾選 → 照舊從右上角選單重開。
                if (deadStreak >= need && plan.status == Status.NO_SAFE_MOVE && prefs().getBoolean(REVIVE_KEY, false) &&
                    revivesUsed < MAX_REVIVES && reviveFails < 2) {
                    val t = Planner.overflowPick(rf, black)
                    if (t != null && tap(t.cx * s.k, t.cy * s.k)) {
                        Logger.log("  確認沒有安全的步：故意點 $t 讓托盤滿出來，接著在 Out of space 彈窗按免費 Revive（本局已用 $revivesUsed 次）")
                        // 不當成一般點擊核對；萬一沒有跳出彈窗（例如其實配上了），托盤改用畫面判讀
                        last = null; deadStreak = 0; deadSig = null; prevSig = null; trayModel = null
                        Thread.sleep(1200)
                        continue
                    }
                }
                if (deadStreak >= need || stuckTooLong) {
                    if (plan.status == Status.NO_SAFE_MOVE && deadStreak >= need) {
                        val conf = ExperiencePolicy.deadConfident(plan, rf, deadStreak, memOn)
                        val credit = experience.confirmDead(stateKey, conf)
                        Logger.log("  經驗圖：" + (credit?.let { "確認死局，${it.note}；${experience.summary()}" }
                            ?: "死局不寫入（低信心：托盤 ${plan.trayNote}、版面記憶${if (memOn) "在用" else "停用"}）"))
                    }
                    if (restarts >= MAX_RESTARTS) { stop("同一關已重開 $MAX_RESTARTS 次仍未過關"); break }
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
            val iqTest = plan.status == Status.MATCH && IqBadge.same == null && (pick.badge || plan.type in badgeTray)
            if (iqTest) Logger.log("  （自動測試：IQ 加分牌和一般的同種牌能不能消去）")
            val pickIdx = a.tiles.indexOf(pick)
            last = LastTap(pick, plan.type, plan.status, plan.tray, trayN, step, iqTest,
                stateKey, if (memOn && pickIdx in ids.indices) ids[pickIdx] else -1,
                if (memOn) plan.candidates.filter { it in ids.indices && it != pickIdx }.map { ids[it] }.toIntArray() else IntArray(0),
                plan.trayConfident)
            tapRect = intArrayOf(pick.l, pick.t, pick.r, pick.b)
            tapFocus = focusSig(s.img, tapRect); tapAt = System.currentTimeMillis()
            prevSig = null; prevFocus = null; stableRun = 0
            Thread.sleep(POST_TAP_MS)
          } catch (e: Throwable) {
            if (e is InterruptedException) throw e
            consecutiveErrors++
            Logger.log("本輪例外（第 $consecutiveErrors 次，略過這一輪）：" + e.stackTraceToString().take(1500))
            if (consecutiveErrors >= 5) { stop("連續 5 輪例外：${e.javaClass.simpleName}"); break }
            prevSig = null; last = null
            Thread.sleep(1000)
          }
        }
    }
}
