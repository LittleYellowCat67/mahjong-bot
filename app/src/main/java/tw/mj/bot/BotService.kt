package tw.mj.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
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
    /** v2.7：各階段耗時、面板統計、記憶牌 */
    private val phases = PhaseClock()
    private val stats = RunStats()
    private val memTiles = MemoryTiles()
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
        const val POST_TAP_MS = 150L    // v2.7：250 → 150（點擊後本來就會等「畫面真的變了」最多 1.5 秒）
        /** v2.7 設定鍵：顯示資訊面板 */
        const val PANEL_KEY = "panel"
        /** v2.7 設定鍵：開始時若在關卡中，先重開 → 回首頁 → 重新進入（確定關卡編號、乾淨的盤面） */
        const val SYNC_KEY = "syncOnStart"
        /** v2.10：Vita Mahjong 的套件名稱（還沒進過關卡、不知道遊戲是哪個 App 時用） */
        const val GAME_PKG = "com.vitastudio.mahjong"
        /** v2.7 設定鍵：使用者指定的目前關卡（下次開始時套用一次） */
        const val LEVEL_KEY = "levelOverride"

        /** v2.6：bot 是否正在執行（App 畫面用：執行中不能清除學到的新牌） */
        @Volatile var isRunning = false; private set
        /** v2.6 設定鍵：程序被系統關掉後自動繼續（預設開） */
        const val AUTO_RESUME_KEY = "autoResume"
        /** v2.6 設定鍵：遊戲不在前景（桌面、商店）太久時自動開回遊戲；廣告關不掉時重開遊戲畫面（預設開） */
        const val RELAUNCH_KEY = "relaunch"
        /** 執行中的標記（程序被系統關掉時留著，下次服務連上時據此自動繼續） */
        private const val WAS_RUNNING = "wasRunning"
        /** 主迴圈多久沒有心跳就由看門狗重新啟動 */
        const val WATCHDOG_MS = 90_000L
        /** 執行中最後一次記錄「還活著」的時間 */
        private const val ALIVE_AT = "aliveAt"
    }

    override fun onServiceConnected() {
        // v2.6：先裝崩潰攔截，再做其他事（之後任何執行緒沒接住的例外都會寫進 log）
        Diag.installCrashHandler(this)
        Logger.init(this)
        val exit = Diag.logExitReasons(this)
        ads = AdCloser(this)
        // v2.9：廣告處理中，截圖若是遊戲自己的畫面就不按返回鍵（首頁按返回 = 離開遊戲對話框）
        ads.gameScreen = { img ->
            val sc = Screens.scene(img.scaledToWidth(Vision.W))
            if (sc == Screens.Scene.HOME || sc == Screens.Scene.LEVEL || sc == Screens.Scene.QUIT || sc == Screens.Scene.OPTIONS) sc.label else null
        }
        val (rw, rh) = Screen.real(this)
        ads.setScreen(rw, rh)
        loadBank()
        IqBadge.fromPref(prefs().getInt(IqBadge.PREF_KEY, 0))
        Logger.log("IQ 加分牌：${IqBadge.describe()}")
        Logger.log("螢幕：實際 ${rw}x$rh（displayMetrics ${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels}）")
        addOverlay(rw, rh)
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 10_000)
        maybeAutoResume(exit)
    }

    // ---------- v2.6：自動繼續、看門狗 ----------

    /** 主迴圈每一輪更新（看門狗用）；phase = 目前在做什麼（卡住時寫進 log） */
    @Volatile private var lastBeat = 0L
    @Volatile private var phase = ""
    private var lastWatchdogFire = 0L
    private fun beat(p: String) { lastBeat = System.currentTimeMillis(); phase = p }

    private var lastAliveSave = 0L
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            try {
                val now = System.currentTimeMillis()
                // 執行中每 30 秒記一次「還活著」：被關掉後重新連上時，太久以前的執行不自動繼續
                if (running && now - lastAliveSave > 30_000) { lastAliveSave = now; prefs().edit().putLong(ALIVE_AT, now).apply() }
                if (running && lastBeat > 0 && now - lastBeat > WATCHDOG_MS && now - lastWatchdogFire > WATCHDOG_MS) {
                    lastWatchdogFire = now
                    Logger.log("看門狗：主迴圈 ${(now - lastBeat) / 1000} 秒沒有動作（最後在：$phase）→ 重新啟動主迴圈")
                    startLoop("看門狗重新啟動")
                }
            } catch (_: Throwable) {}
            main.postDelayed(this, 10_000)
        }
    }

    private val autoResume = Runnable {
        try {
            if (!running) {
                Logger.log("=== 自動繼續（上次執行中程序被關掉）")
                toast("MahjongBot：自動繼續")
                startLoop("自動繼續")
            }
        } catch (t: Throwable) { Logger.log("自動繼續失敗：$t") }
    }

    /**
     * 上次執行中、程序卻被關掉（崩潰、被系統或手機管家清掉）→ 8 秒後自動按 ▶。
     * 使用者自己停止、或在設定裡關掉無障礙服務（會呼叫 onDestroy）都不會自動繼續。30 分鐘內最多 3 次，避免一直重複崩潰。
     */
    private fun maybeAutoResume(exit: String?) {
        val p = prefs()
        if (!p.getBoolean(WAS_RUNNING, false)) return
        if (!p.getBoolean(AUTO_RESUME_KEY, true)) { Logger.log("上次執行中被關掉；設定為不自動繼續"); p.edit().putBoolean(WAS_RUNNING, false).apply(); return }
        val now = System.currentTimeMillis()
        // 手機剛開機（服務在開機時連上）、或上次執行已經是很久以前：不自動繼續（不要開機後自己打開遊戲）
        if (android.os.SystemClock.elapsedRealtime() < 180_000L) {
            Logger.log("上次執行中被關掉，但手機剛開機 → 不自動繼續"); p.edit().putBoolean(WAS_RUNNING, false).apply(); return
        }
        val alive = p.getLong(ALIVE_AT, 0L)
        if (alive > 0 && now - alive > 15 * 60_000L) {
            Logger.log("上次執行中被關掉，但那已經是 ${(now - alive) / 60_000} 分鐘前 → 不自動繼續"); p.edit().putBoolean(WAS_RUNNING, false).apply(); return
        }
        val recent = (p.getString("resumes", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.filter { now - it < 30 * 60_000L }
        if (recent.size >= 3) {
            Logger.log("上次執行中被關掉，但 30 分鐘內已自動繼續 ${recent.size} 次 → 這次不自動繼續（請看 log 裡的崩潰訊息）")
            p.edit().putBoolean(WAS_RUNNING, false).apply()
            toast("MahjongBot 一直被關掉，已停止自動繼續")
            return
        }
        p.edit().putString("resumes", (recent + now).joinToString(",")).apply()
        Logger.log("上次執行中被關掉${exit?.let { "（$it）" } ?: ""} → 8 秒後自動繼續（按 ▶／■ 可取消）")
        main.postDelayed(autoResume, 8000)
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

    /**
     * 有變更才存；先寫暫存檔再改名，存到一半被關掉也不會留下壞檔。
     * v2.6：log 寫「實際存了幾種」（只存遊戲確認過的）；舊版寫全部線上種類數，和下次讀回的數字對不上（19 vs 18）。
     */
    private fun saveLearned() {
        if (!TileBank.onlineDirty) return
        try {
            val tmp = java.io.File(filesDir, "$LEARNED_FILE.tmp")
            val n = tmp.outputStream().use { TileBank.saveOnline(it) }
            if (!tmp.renameTo(learnedFile())) { learnedFile().delete(); tmp.renameTo(learnedFile()) }
            Logger.log("學到的新牌已存檔：$n 種（遊戲確認過的；這一關暫用、還沒確認的 ${TileBank.onlineClasses - n} 種不存）")
        } catch (e: Throwable) { Logger.log("學到的新牌存檔失敗：$e") }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // v2.6：主執行緒上的例外會讓整個程序結束 → 全部接住
        try {
            if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && ::ads.isInitialized) {
                val p = event.packageName?.toString() ?: return
                ads.onWindow(p, event.className?.toString() ?: "", System.currentTimeMillis())
            }
        } catch (t: Throwable) { Logger.log("無障礙事件處理失敗：$t") }
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        // 走到這裡 = 服務被正常關掉（使用者在設定裡關掉無障礙服務等）：不要自動繼續
        try { prefs().edit().putBoolean(WAS_RUNNING, false).apply() } catch (_: Throwable) {}
        main.removeCallbacks(watchdog); main.removeCallbacks(autoResume)
        if (running) Logger.log("=== 無障礙服務被關掉，bot 停止")
        saveLearned()
        running = false; isRunning = false
        loopGen.incrementAndGet()
        try { setRecording(false); finishRecording(true, "stop") } catch (_: Throwable) {}
        btn?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        exec.shutdownNow()
        super.onDestroy()
    }

    // ---------- 可拖動的開關按鈕 ----------

    // ---------- v2.7 懸浮介面（參考 BlockBlastBot：可拖動的控制列＋固定位置的資訊面板）----------
    private var bar: LinearLayout? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var panel: TextView? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var syncBtn: TextView? = null
    /** 使用者按了 ⟳：下一個關卡畫面先「重開 → 回首頁 → 重新進入」（讀出關卡編號、從乾淨的盤面開始） */
    @Volatile private var syncRequested = false
    /** 手動按「開始」才在第一個關卡畫面同步；看門狗、自動繼續重新啟動時不重開（不丟掉進度） */
    @Volatile private var syncOnThisStart = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun roundBtn(label: String, color: Int): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setBackgroundColor(color)
    }

    private fun addOverlay(realW: Int, realH: Int) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        // ---- 控制列（整條可拖動；位置記住）：▶/■ 開始停止、⟳ 同步關卡
        val run = roundBtn("▶", 0xCC000000.toInt())
        val sync = roundBtn("⟳", 0xCC1E5B8C.toInt())
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(run); addView(sync)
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
            // 預設在下方「洗牌」和「提示」按鈕中間（v2.6：實際螢幕高度 0.915）；拖過就用記住的位置
            x = prefs().getInt("barX", (realW * 0.30f).toInt())
            y = prefs().getInt("barY", (realH * 0.915f).toInt())
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        fun attach(v: TextView, onClick: () -> Unit) {
            v.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; dragging = false }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX; val dy = e.rawY - downY
                        if (!dragging && (abs(dx) > 20 || abs(dy) > 20)) dragging = true
                        if (dragging) { lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt(); try { wm.updateViewLayout(row, lp) } catch (_: Throwable) {} }
                    }
                    MotionEvent.ACTION_UP -> if (!dragging) onClick() else prefs().edit().putInt("barX", lp.x).putInt("barY", lp.y).apply()
                }
                true
            }
        }
        attach(run) { toggle() }
        attach(sync) {
            syncRequested = true
            toast("下一個關卡畫面：重開 → 回首頁 → 重新進入（讀出關卡編號）")
            if (!running) toggle()
        }
        try { wm.addView(row, lp); bar = row; barLp = lp; btn = run; syncBtn = sync } catch (t: Throwable) { Logger.log("懸浮控制列加不上去：$t") }

        // ---- 資訊面板（固定在左上角托盤左側的空白處、不攔截觸控）：第幾關、這關時間、總時間、廣告時間
        if (prefs().getBoolean(PANEL_KEY, true)) {
            val tv = TextView(this).apply {
                textSize = 10f
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(3), dp(6), dp(3))
                setBackgroundColor(0x88000000.toInt())
                text = stats.panel(System.currentTimeMillis())
            }
            val plp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // 關卡畫面的托盤在 x 190～530、y 152～262（寬 720）；左側 x < 180 到盤面上緣（約 y 290）之間是空的
                x = (realW * 0.011f).toInt()
                y = (realH * 0.092f).toInt()
            }
            try { wm.addView(tv, plp); panel = tv; panelLp = plp } catch (t: Throwable) { Logger.log("資訊面板加不上去：$t") }
        }
        main.removeCallbacks(panelTick); main.post(panelTick)
        installRecOverlay(realW, realH)
    }

    /** 錄影疊加用：懸浮元件位置（主執行緒每秒更新，擷取執行緒讀） */
    @Volatile private var ovRects: List<IntArray> = emptyList()
    @Volatile private var panelXY = intArrayOf(0, 0)

    private val panelTick: Runnable = object : Runnable {
        override fun run() {
            try {
                panel?.text = stats.panel(System.currentTimeMillis())
                ovRects = listOfNotNull(viewRect(bar), viewRect(panel))
                viewRect(panel)?.let { panelXY = intArrayOf(it[0], it[1]) }
            } catch (_: Throwable) {}
            main.postDelayed(this, 1000)
        }
    }

    /** v2.7：縮時影片疊加層（抹掉控制列與面板、重畫清楚的面板） */
    private fun installRecOverlay(realW: Int, realH: Int) {
        panelXY = intArrayOf((realW * 0.011f).toInt(), (realH * 0.092f).toInt())
        Recorder.overlay = {
            val now = System.currentTimeMillis()
            RecOverlay(ovRects, if (prefs().getBoolean(PANEL_KEY, true)) stats.panel(now).lines() else emptyList(), panelXY[0], panelXY[1], realW)
        }
    }

    /** 懸浮元件在螢幕上的範圍（錄影時抹掉、換成乾淨重畫的面板） */
    private fun viewRect(v: android.view.View?): IntArray? {
        if (v == null || v.width <= 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    private fun setBtn(s: String) {
        stats.state = when {
            s.startsWith("▶") -> "已停止"
            s.length > 1 -> s.removePrefix("■").trim()
            else -> "執行中"
        }
        if (s.startsWith("▶")) stats.stop(System.currentTimeMillis())
        main.post { btn?.text = s }
    }

    /** v2.7：關卡編號存起來（下次開啟沿用） */
    private fun saveLevelNo() { stats.level?.let { prefs().edit().putInt("levelNo", it).apply() } }
    private fun toast(s: String) = main.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun toggle() {
        main.removeCallbacks(autoResume)
        if (running) {
            running = false; isRunning = false
            loopGen.incrementAndGet()
            prefs().edit().putBoolean(WAS_RUNNING, false).apply()
            setBtn("▶")
            Logger.log("=== 手動停止")
            saveLearned()
            setRecording(false)
            finishRecording(true, "stop")
        } else startLoop("開始")
    }

    /** v2.6：開始（或由看門狗、自動繼續重新開始）一個新的主迴圈；舊的迴圈看到代數不同就會結束 */
    private fun startLoop(why: String) {
        running = true; isRunning = true
        syncOnThisStart = why == "開始"
        val gen = loopGen.incrementAndGet()
        // v2.7：面板統計（總時間只算 bot 在跑的時間；關卡編號：App 裡指定的優先，其次是上次記住的）
        val nowS = System.currentTimeMillis()
        if (!stats.running) stats.start(nowS)
        if (stats.level == null) stats.level = prefs().getInt("levelNo", 0).takeIf { it > 0 }
        prefs().getInt(LEVEL_KEY, 0).takeIf { it > 0 }?.let {
            stats.level = it; stats.pendingLevel = null; stats.levelStartMs = nowS
            prefs().edit().remove(LEVEL_KEY).apply(); saveLevelNo()
            Logger.log("關卡編號：使用 App 裡指定的第 $it 關")
        }
        lastBeat = System.currentTimeMillis(); phase = "啟動"
        prefs().edit().putBoolean(WAS_RUNNING, true).putLong(ALIVE_AT, lastBeat).apply()
        setBtn("■")
        Logger.log("===== $why ===== v${BuildInfo.VERSION}")
        Thread({
            runCatching { loop(gen) }.onFailure {
                Logger.log("例外：" + it.stackTraceToString())
                toast("例外：${it.javaClass.simpleName}: ${it.message}")
            }
            if (loopGen.get() == gen) {
                running = false; isRunning = false; setBtn("▶")
                try { prefs().edit().putBoolean(WAS_RUNNING, false).apply() } catch (_: Throwable) {}
            }
        }, "bot-loop-$gen").start()
    }

    private fun stop(reason: String) {
        Logger.log("=== 停止：$reason")
        saveLearned()
        running = false; isRunning = false
        loopGen.incrementAndGet()
        prefs().edit().putBoolean(WAS_RUNNING, false).apply()
        setBtn("▶")   // v2.1：自動停止後按鈕要回到 ▶（舊版停在 ■，看起來像還在跑）
        setRecording(false)
        finishRecording(true, "stop")
        toast("停止：$reason")
    }

    // ---------- 截圖 / 點擊 ----------

    /**
     * 無障礙截圖。v2.6：
     *  - 回呼在 [exec] 執行緒上跑，舊版沒有 try/catch：轉換失敗（記憶體不足、硬體緩衝區格式不支援…）丟出的例外沒人接住，
     *    整個程序會結束 —— 12/05 兩次在廣告中程序消失時，螢幕擷取都已停止、正好全靠這條路截圖。
     *  - 超過 3 秒才回來的結果，舊版留下一張沒人回收的 4.6 MB 點陣圖；現在由回呼自己回收。
     *  - 硬體緩衝區一定關閉。
     */
    private fun capture(): Bitmap? {
        // v2.11（12/07 log 093130：一直出現「截圖失敗 code=3」= 要求得太快）：兩次無障礙截圖至少隔 350 ms
        val wait = lastA11yReq + 350 - System.currentTimeMillis()
        if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) {}
        lastA11yReq = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        // 0 = 等待中、1 = 已交付、2 = 已放棄（逾時）
        val state = AtomicInteger(0)
        val box = arrayOfNulls<Bitmap>(1)
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) {
                    var hb: HardwareBuffer? = null
                    try {
                        hb = r.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                        val bmp = try { hw?.copy(Bitmap.Config.ARGB_8888, false) } finally { hw?.recycle() }
                        if (state.compareAndSet(0, 1)) box[0] = bmp else bmp?.recycle()
                    } catch (t: Throwable) {
                        Logger.log("截圖轉換失敗：$t")
                    } finally {
                        try { hb?.close() } catch (_: Throwable) {}
                        latch.countDown()
                    }
                }
                override fun onFailure(code: Int) {
                    try {
                        val t = System.currentTimeMillis()
                        if (code != 3 || t - a11yFailLog > 60_000) { a11yFailLog = t; Logger.log("截圖失敗 code=$code" + if (code == 3) "（要求太快；之後一分鐘內不再記）" else "") }
                    } finally { latch.countDown() }
                }
            })
        } catch (t: Throwable) {
            Logger.log("無法要求截圖：$t")
            return null
        }
        if (!latch.await(3, TimeUnit.SECONDS)) {
            if (state.compareAndSet(0, 2)) { Logger.log("截圖 3 秒沒有回來，略過這張"); return null }
            latch.await(500, TimeUnit.MILLISECONDS)     // 剛好在這時交付
        }
        return box[0]
    }

    /** 回傳手勢是否由系統完成；取消的手勢絕不能當成已點到牌。 */
    private fun tap(x: Float, y: Float): Boolean {
        // v2.6：座標夾在螢幕內（負數座標會讓 GestureDescription 丟出例外）
        val (rw, rh) = screenReal
        val px = x.coerceIn(1f, (rw - 1).toFloat().coerceAtLeast(1f)); val py = y.coerceIn(1f, (rh - 1).toFloat().coerceAtLeast(1f))
        return try {
            val p = Path().apply { moveTo(px, py) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
                .build()
            val latch = CountDownLatch(1)
            val completed = java.util.concurrent.atomic.AtomicBoolean(false)
            val sent = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { completed.set(true); latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { Logger.log("手勢被取消 ($px,$py)"); latch.countDown() }
            }, null)
            if (!sent) { Logger.log("手勢送不出去 ($px,$py)"); return false }
            latch.await(2, TimeUnit.SECONDS) && completed.get()
        } catch (t: Throwable) { Logger.log("手勢失敗 ($px,$py)：$t"); false }
    }

    /** v2.6：實際螢幕尺寸（第一次用到時查詢） */
    private val screenReal: Pair<Int, Int> by lazy { Screen.real(this) }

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

    /**
     * 全螢幕畫面：有開螢幕擷取（MediaProjection）就用它，沒有就用無障礙截圖。
     * v2.6：螢幕擷取連續 8 張全黑（vivo 的「已遮擋隱私應用程式」等會把共用畫面遮掉）而無障礙截圖正常時，
     * 改用無障礙截圖 2 分鐘，並在 log 說明。
     */
    private var projBlank = 0
    private var bothBlackLog = 0L
    /** v2.11：這次執行中已確認螢幕擷取會全黑（無障礙截圖正常） */
    private var projBlackKnown = false
    /** v2.11：上一次要求無障礙截圖的時間（系統規定兩次至少隔約 333 ms，太快會回 code=3） */
    @Volatile private var lastA11yReq = 0L
    private var a11yFailLog = 0L
    private var preferA11yUntil = 0L
    private fun fullImg(): Img? {
        val cap = CaptureService.instance
        val now = System.currentTimeMillis()
        if (cap != null && now >= preferA11yUntil) {
            val g = cap.grab()
            if (g != null) {
                // v2.10（12/07 log 085107）：我們自己的資訊面板和控制列也會被截進來，舊的 looksBlank（整張 20×20 取樣）
                // 因此永遠不成立 → 這條後備從沒啟動過。改成「畫面中段全黑」（AdX.blackout，避開面板和控制列）。
                if (!g.looksBlank() && !AdX.blackout(g)) {
                    if (projBlackKnown) { projBlackKnown = false; Logger.log("螢幕擷取恢復正常 → 改回螢幕擷取") }
                    projBlank = 0; return g
                }
                // v2.11（12/07 log 093130：這支手機的螢幕擷取一直是黑的；10 分鐘後改回螢幕擷取時，全黑的截圖又進了
                // 主迴圈，點擊核對看到「托盤 0 張」而學錯牌）：已知螢幕擷取會黑掉時，第一張黑的就改用無障礙截圖；
                // 第一次也只等 2 張（舊版 8 張）。
                if (!projBlackKnown && ++projBlank < 2) return g
                projBlank = 0
                val a = a11yImg()
                if (a != null && !a.looksBlank() && !AdX.blackout(a)) {
                    preferA11yUntil = now + 600_000
                    if (!projBlackKnown) Logger.log("螢幕擷取全黑，無障礙截圖卻正常 → 改用無障礙截圖（每 10 分鐘再試一次螢幕擷取；螢幕共用可能被系統遮擋，vivo 請在通知欄按「繼續共用」）")
                    projBlackKnown = true
                    return a
                }
                if (a != null && now - bothBlackLog > 60_000) {
                    bothBlackLog = now
                    Logger.log("螢幕擷取和無障礙截圖都是全黑（只看得到我們自己的面板）→ 最上層的視窗受保護（廣告，或遊戲自己的畫面）")
                }
                return a ?: g
            }
        }
        return a11yImg()
    }

    private fun a11yImg(): Img? {
        val b = capture() ?: return null
        return try {
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            Img(b.width, b.height, px)
        } finally { b.recycle() }
    }

    // ---------- v2.6：把遊戲叫回前景 ----------

    private var lastLaunchAt = 0L
    private val launchTimes = ArrayDeque<Long>()
    private var launchLimitLogAt = 0L

    /** 預設桌面 App 的套件名稱（vivo：com.android.launcher3） */
    private val homePkg: String by lazy {
        try {
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName ?: ""
        } catch (_: Throwable) { "" }
    }

    private fun relaunchAllowed() = prefs().getBoolean(RELAUNCH_KEY, true)

    /** 在迴圈執行緒上等待；停止或換代時提早結束（回傳 false） */
    private fun nap(ms: Long, gen: Int): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (!running || loopGen.get() != gen) return false
            Thread.sleep(minOf(250L, end - System.currentTimeMillis()).coerceAtLeast(1L))
        }
        return true
    }

    /**
     * v2.6：把遊戲叫回前景（BlockBlastBot v3.11 的作法）：送啟動 Intent，4 秒後前景還不是遊戲 → 回桌面點遊戲圖示。
     * hard = 先結束遊戲工作中的所有畫面（包括卡住的廣告畫面）再開。30 分鐘內最多 6 次。
     */
    private fun relaunchGame(hard: Boolean, why: String, gen: Int): Boolean {
        // v2.10（12/07 08:50:19「還不知道遊戲是哪個 App」→ 不重開、一直按返回鍵）：還沒進過關卡時，用前景的遊戲套件
        val pkg = ads.gamePkg.ifEmpty { ads.fgPkg.takeIf { it == GAME_PKG || it.contains("mahjong", ignoreCase = true) } ?: "" }
        if (pkg.isEmpty()) { Logger.log("想重新開啟遊戲（$why），但還不知道遊戲是哪個 App（要先進過一次關卡）"); return false }
        val now = System.currentTimeMillis()
        while (launchTimes.isNotEmpty() && now - launchTimes.first() > 30 * 60_000L) launchTimes.removeFirst()
        if (launchTimes.size >= 6) {
            if (now - launchLimitLogAt > 60_000) { launchLimitLogAt = now; Logger.log("30 分鐘內已重新開啟遊戲 6 次，先不再重開（$why）") }
            return false
        }
        launchTimes.addLast(now); lastLaunchAt = now
        ads.grace(now + 30_000)
        Logger.log("=== 重新開啟遊戲（${if (hard) "先關掉遊戲的畫面再開" else "叫回前景"}）：$why")
        setBtn("■ 開遊戲")
        pauseRecordingFrom(System.nanoTime())
        // v2.9（使用者 12/07：「要關掉的話要滑掉」— 遊戲裡的 Quit 不能用）：要真的關掉遊戲時，到「最近使用的 App」把遊戲的
        // 卡片往上滑掉。只在遊戲本身在前景時做（這時正中間的卡片就是遊戲），否則略過、直接用啟動 Intent。
        if (hard && ads.fgPkg == pkg) {
            val (rw, rh) = screenReal
            Logger.log("  關掉遊戲：開「最近使用的 App」→ 把正中間的遊戲卡片往上滑掉")
            performGlobalAction(GLOBAL_ACTION_RECENTS)
            if (!nap(1500, gen)) return false
            swipe(rw * 0.5f, rh * 0.5f, rw * 0.5f, rh * 0.06f)
            if (!nap(1000, gen)) return false
            performGlobalAction(GLOBAL_ACTION_HOME)
            if (!nap(800, gen)) return false
        }
        var sent = false
        try {
            val i = packageManager.getLaunchIntentForPackage(pkg)
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or (if (hard) Intent.FLAG_ACTIVITY_CLEAR_TASK else Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                startActivity(i); sent = true
            } else Logger.log("  找不到 $pkg 的啟動畫面")
        } catch (t: Throwable) { Logger.log("  啟動 Intent 失敗：$t") }
        if (!nap(4000, gen)) return sent
        if (ads.fgPkg == pkg) { Logger.log("  遊戲已回到前景（啟動 Intent）"); return true }
        // vivo 等手機可能擋「從背景開啟畫面」：回桌面、用手勢點遊戲圖示
        performGlobalAction(GLOBAL_ACTION_HOME)
        if (!nap(1500, gen)) return sent
        // v2.8（12/06 17:46:53「桌面第一頁找不到 Vita Mahjong」）：在桌面上再送一次啟動 Intent（vivo 擋的是「從背景開啟」，
        // 桌面在前景時常常就放行）；還不行再翻頁找圖示（最多 4 頁）
        try {
            packageManager.getLaunchIntentForPackage(pkg)?.let { i -> i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED); startActivity(i) }
        } catch (t: Throwable) { Logger.log("  桌面上再送啟動 Intent 失敗：$t") }
        if (!nap(2500, gen)) return sent
        if (ads.fgPkg == pkg) { Logger.log("  遊戲已回到前景（在桌面上再送一次啟動 Intent）"); return true }
        val (rw, rh) = screenReal
        var res = clickLauncherIcon(pkg)
        var page = 0
        while (res.startsWith("找不到") && page < 4) {
            page++
            swipe(rw * 0.85f, rh * 0.5f, rw * 0.15f, rh * 0.5f)      // 下一頁
            if (!nap(900, gen)) return sent
            res = clickLauncherIcon(pkg)
        }
        Logger.log("  啟動 Intent ${if (sent) "送出了但前景是 ${ads.fgPkg}" else "送不出去"} → 回桌面點圖示：$res${if (page > 0) "（翻了 $page 頁）" else ""}")
        nap(3000, gen)
        return true
    }

    /** v2.8：滑動手勢（桌面翻頁用） */
    private fun swipe(x0: Float, y0: Float, x1: Float, y1: Float): Boolean = try {
        val p = Path().apply { moveTo(x0, y0); lineTo(x1, y1) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 300)).build(), null, null)
    } catch (t: Throwable) { Logger.log("滑動失敗：$t"); false }

    /** 在桌面找遊戲圖示（文字或說明等於 App 名稱）並用手勢點它 */
    private fun clickLauncherIcon(pkg: String): String {
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString().trim() } catch (_: Throwable) { "" }
        if (label.isEmpty()) return "不知道 App 名稱"
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return "讀不到桌面"
        val q = ArrayDeque<AccessibilityNodeInfo>(); q.add(root); var seen = 0
        while (q.isNotEmpty() && seen < 800) {
            val n = q.removeFirst(); seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            val t = (n.text ?: n.contentDescription)?.toString()?.trim() ?: continue
            if (!t.equals(label, ignoreCase = true)) continue
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.isEmpty) continue
            tap(r.exactCenterX(), r.exactCenterY())
            return "點了「$label」(${r.centerX()},${r.centerY()})"
        }
        return "找不到「$label」"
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
        stats.attempts++; memTiles.reset()
        setRecording(false)
        finishRecording(false, "lost")   // 輸掉的那局：刪除影片（規則照舊）
        tap(668f * k, 110f * k)
        // v2.9：確認選單（Options）真的打開了才按它的 Restart（位置用偵測到的按鈕）；2.5 秒內沒看到選單才退回固定位置
        val until = System.currentTimeMillis() + 2500
        var opt: Screens.Options? = null
        Thread.sleep(700)
        while (opt == null && System.currentTimeMillis() < until) {
            val s = shoot() ?: break
            opt = Screens.options(s.img)
            if (opt == null) Thread.sleep(300)
        }
        if (opt != null) tap(opt.restart.cx * k, opt.restart.cy * k)
        else { Logger.log("  沒看到關卡選單（Options）→ 點固定位置的 Restart (565,1307)"); tap(565f * k, 1307f * k) }
        Thread.sleep(3000)
    }

    /**
     * Out of space 彈窗：按鈕位置由顏色偵測（[Screens.outOfSpace]）。v2.0 固定點 (360,1090)，
     * 但 Restart 實際在 y≈957–1075，1090 落在按鈕下方 → 沒反應（測試者回報的「卡在 Out of space」）。
     * 「Skip this level」一律不碰。
     */
    private fun tapOosRestart(k: Float, b: Screens.Button?) {
        stats.attempts++; memTiles.reset()
        pauseRecordingFrom(lastGameNs)
        finishRecording(false, "lost")
        // 偵測不到按鈕時的後備位置：測試者截圖量到的 Restart 中心 (360, 1015)
        val x = b?.cx ?: 360; val y = b?.cy ?: 1015
        if (!tap(x * k, y * k)) Logger.log("Out of space：Restart 手勢未送達，下一輪重試")
        Thread.sleep(3000)
    }

    /**
     * v2.7「同步關卡」：重開本關 → 左上角返回鍵回首頁 → 從首頁的「Level N」重新進入。
     * 使用者：中途開始時只按返回不夠（盤面不會重置），要先重開再退出重進；首頁按鈕上讀得到目前第幾關。
     *
     * v2.9（使用者 12/07 截圖：首頁的 Level 13 認不出來、卡在「Quit / Are you sure you want to quit?」）：
     * 改成看每一張截圖是哪一種畫面（[Screens.scene]）再決定下一步：
     *  - 關卡：還沒重開 → 點右上角選單；已重開 → 點左上角返回鍵（最多 3 次）
     *  - 關卡選單：還沒重開 → 按選單裡的 Restart；已重開 → 點 X 關掉
     *  - 首頁：讀 Level N、按它進入 → 完成
     *  - 離開遊戲對話框：點 X（絕不按 Quit）；其他遊戲彈窗：點 X
     *  - Out of space：按 Restart（也算重開了）；結果畫面：讀按鈕上的 Level N、按它
     *  - 全黑、不認得：等（40 秒內沒回到首頁就放棄，照常繼續）
     */
    private fun syncLevel(k: Float, gen: Int): Boolean {
        Logger.log("=== 同步關卡：重開 → 回首頁 → 重新進入")
        setBtn("■ 同步關卡")
        var restarted = false; var menuTaps = 0; var backTaps = 0; var lastAct = 0L
        var prev: Screens.Scene? = null
        val until = System.currentTimeMillis() + 40_000
        fun act(gap: Long) = System.currentTimeMillis() - lastAct >= gap
        while (running && loopGen.get() == gen && System.currentTimeMillis() < until) {
            beat("同步關卡")
            val s = shoot() ?: run { Thread.sleep(500); null } ?: continue
            val sc = Screens.scene(s.img)
            if (sc != prev) { Logger.log("  同步：畫面＝${sc.label}"); prev = sc }
            when (sc) {
                Screens.Scene.HOME -> {
                    val p = Screens.primaryButton(s.img)!!
                    val n = LevelOcr.read(s.img, p.b)
                    stats.pendingLevel = n
                    Logger.saveImg(s.img, "sync_home")
                    Logger.log("  首頁：按鈕 ${p.b}" + (if (n != null) "，Level $n" else "（讀不到關卡編號：${LevelOcr.lastNote}）") + "（截圖 sync_home）")
                    tap(p.b.cx * k, p.b.cy * k)
                    Thread.sleep(2500)
                    setBtn("■")
                    return true
                }
                Screens.Scene.LEVEL -> if (act(2500)) {
                    if (!restarted) {
                        if (menuTaps < 3) { menuTaps++; Logger.log("  同步：關卡畫面 → 點右上角選單（第 $menuTaps 次）"); tap(668f * k, 110f * k); lastAct = System.currentTimeMillis() }
                        else { restarted = true; Logger.log("  同步：選單打不開，直接回首頁") }
                    } else if (backTaps < 3) {
                        backTaps++; Logger.log("  同步：已重開 → 點左上角返回鍵（第 $backTaps 次）"); tap(50f * k, 108f * k); lastAct = System.currentTimeMillis()
                    }
                }
                Screens.Scene.OPTIONS -> if (act(1200)) {
                    val o = Screens.options(s.img)!!
                    if (!restarted) {
                        Logger.log("  同步：關卡選單 → 按 Restart ${o.restart}")
                        stats.attempts++; memTiles.reset(); setRecording(false); finishRecording(false, "lost")
                        tap(o.restart.cx * k, o.restart.cy * k); restarted = true
                    } else { Logger.log("  同步：關卡選單 → 點 X 關掉 (${o.close.x},${o.close.y})"); tap(o.close.x * k, o.close.y * k) }
                    lastAct = System.currentTimeMillis()
                }
                Screens.Scene.QUIT -> if (act(1500)) {
                    val x = Screens.quitDialog(s.img)!!
                    Logger.log("  同步：「確定要離開遊戲？」→ 點 X (${x.x},${x.y})（不按 Quit）截圖=${Logger.saveFrame(0, s.img)}")
                    tap(x.x * k, x.y * k); lastAct = System.currentTimeMillis()
                }
                Screens.Scene.OOS -> if (act(2500)) {
                    Logger.log("  同步：Out of space → 按 Restart")
                    tapOosRestart(k, Screens.outOfSpace(s.img)?.restart); restarted = true; lastAct = System.currentTimeMillis()
                }
                Screens.Scene.RESULT -> if (act(2500)) {
                    val p = Screens.primaryButton(s.img)!!
                    val n = LevelOcr.read(s.img, p.b)
                    stats.pendingLevel = n
                    Logger.log("  同步：結果畫面 → 按主要按鈕 ${p.b}" + (if (n != null) "（Level $n）" else ""))
                    tap(p.b.cx * k, p.b.cy * k)
                    Thread.sleep(2500)
                    setBtn("■")
                    return n != null
                }
                Screens.Scene.POPUP -> if (act(2000)) {
                    val x = Screens.dialogClose(s.img)!!
                    Logger.log("  同步：遊戲彈窗 → 點 X (${x.x},${x.y})")
                    tap(x.x * k, x.y * k); lastAct = System.currentTimeMillis()
                }
                Screens.Scene.BLACK, Screens.Scene.OTHER -> {}
            }
            Thread.sleep(500)
        }
        shoot()?.let { Logger.saveImg(it.img, "sync_fail") }
        Logger.log("  同步關卡：40 秒內沒有回到首頁，照常繼續（最後的畫面＝${prev?.label}，截圖 sync_fail）")
        setBtn("■")
        return false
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
        val stuckTaps = HashMap<Tile, Int>()        // v2.7：這段（同一個已消對數）裡點了沒反應的次數
        var stuckPairs = -1
        var lastCount = -1
        var last: LastTap? = null
        var trayModel: MutableList<Int>? = null   // null = 不確定，改用畫面判讀（托盤清空後開始記錄）
        var pairs = 0
        var rechecks = 0          // 連續「重新辨識」次數（不算進重開）
        var deadStreak = 0        // 連續「規則上沒有安全的步」次數
        var deadSig: IntArray? = null
        var emptyStreak = 0       // v2.6：連續幾次分析盤面上一張牌都沒有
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

        val hiddenTray = ArrayList<Int>()   // v2.8：托盤裡讀不到的牌（種類），見 Planner.hiddenTray
        fun resetLevelState() {
            black.clear(); lastCount = -1; last = null; badgeTray.clear(); stuckTaps.clear(); stuckPairs = -1
            trayModel = ArrayList(); pairs = 0; rechecks = 0; deadStreak = 0; deadSig = null; sinceProgress = 0
            hiddenTray.clear()
            prevSig = null
            Recognizer.reset()
            // v2.1：學到的新牌保留（重開、換關都不清掉）並存檔，下次執行沿用
            saveLearned()
            revivesUsed = 0; reviveFails = 0; afterRevive = false; oosNoButtons = 0
            attemptStarted = false
            unknownFree.clear(); unknownWarned.clear()
        }

        var consecutiveErrors = 0  // v2.1：單一輪的例外不再讓整個 bot 停止（連續 5 次才停）
        // v2.6：前景不是遊戲的起始時間、螢幕擷取是否還在、非關卡畫面卡住的處理
        var notGameSince = 0L
        var hadCapture = CaptureService.instance != null
        var nonLevelSince = 0L        // 這一段非關卡畫面從什麼時候開始
        var nonLevelActAt = 0L        // 上一次在非關卡畫面做補救（返回鍵、重開遊戲）的時間
        var nonLevelBacks = 0
        // v2.7
        phases.resetRun()
        var lastLevelAt = 0L          // 上一次看到關卡畫面（托盤在）的時間
        var noTrayStreak = 0          // 連續幾次看不到托盤
        var levelPeak = 0             // 這一關看過的最多牌數（過關判斷：開局要有 6 張以上）
        var levelTaps = 0             // 這一關成功送出的點擊數
        var wonLast = false           // 剛判定過關（回到關卡畫面時當成新關卡）
        var startCheck = syncOnThisStart         // 開始後的第一個畫面：在關卡中就先同步（重開 → 回首頁 → 重新進入）
        var pendingFlip: Tile? = null // 剛翻的記憶牌（下一輪確認真的翻開了）
        var pendingAuto: Pair<Tile, Tile>? = null   // 翻第二張同種記憶牌（下一輪確認兩張一起消去）
        var loneTaps = 0              // 收尾後備偵測點擊次數
        val dialogTaps = HashMap<Long, Int>()        // 彈窗 X 每個位置點過幾次
        var oosIgnoredWarn = 0L
        var blackSeenAt = 0L          // v2.8：截圖開始全黑的時間（受保護的廣告視窗）
        var gameBlackRelaunches = 0   // v2.10：遊戲自己的畫面截不到 → 重開遊戲的次數（看到正常畫面就歸零）
        var lastScene: Screens.Scene? = null   // v2.9：非關卡畫面的分類（換了才記 log）
        var lastDialogX = 0L
        memTiles.reset()
        while (running && loopGen.get() == gen) {
          try {
            beat("輪詢")
            // v2.1：有螢幕擷取（MediaProjection）時截圖不限次數 → 輪詢間隔 120 ms；只有無障礙截圖時維持 350 ms（系統限制）
            val fast = CaptureService.instance != null
            if (hadCapture && !fast) {
                // v2.6：螢幕擷取在執行中被停掉（12/05 23:06 vivo 的「已遮擋隱私應用程式」）：說清楚，不再默默變慢
                Logger.log("螢幕擷取被停止了（系統或使用者停止了螢幕共用）→ 改用無障礙截圖（較慢）、這段不錄影；要恢復請回 App 再按「開始螢幕擷取」")
                toast("螢幕擷取被停止：改用無障礙截圖，不錄影")
            }
            hadCapture = fast
            val iterT0 = System.currentTimeMillis()
            Thread.sleep(if (fast) POLL_FAST_MS else POLL_SLOW_MS)
            val tPoll = System.currentTimeMillis() - iterT0

            // ---- 廣告／商店（沿用 JellyBot 的 AdCloser）：一定在遊戲邏輯之前
            val tNow = System.currentTimeMillis()
            if (prefs().getBoolean("adClose", true)) {
                val ctx = ads.context(tNow)
                if (ctx != AdCloser.Ctx.NONE) {
                    beat("廣告")
                    if (!ads.inEpisode()) stats.ads++     // v2.7：新的一段廣告
                    val adT0 = iterT0
                    try {
                    nonLevelSince = 0L          // 廣告時間不算在「非關卡畫面卡住」裡
                    pauseRecordingFrom(System.nanoTime() - 300_000_000L)
                    val img = fullImg()
                    val d = ads.step(ctx, img, tNow) { x, y -> tap(x.toFloat(), y.toFloat()) }
                    prevSig = null; last = null
                    if (d == AdCloser.RELAUNCH || d == AdCloser.RELAUNCH_HARD) {
                        // v2.6：舊版在商店退不回來時直接停止 bot（要使用者手動處理）；現在把遊戲叫回來
                        if (relaunchAllowed()) relaunchGame(d == AdCloser.RELAUNCH_HARD, ads.lastNote, gen)
                        else Logger.log("（設定為不自動重開遊戲：${ads.lastNote}）")
                        continue
                    }
                    setBtn("■ 廣告")
                    Thread.sleep(d.coerceIn(100L, 3000L))
                    continue
                    } finally {
                        val dt = System.currentTimeMillis() - adT0
                        stats.adMs += dt
                        phases.add(PhaseClock.AD, dt); phases.flushNoStep()
                    }
                } else if (ads.inEpisode()) {
                    ads.endEpisode("game in front: ${ads.fgCls.substringAfterLast('.')}")
                    setBtn("■")
                }
            }
            // 前景不是遊戲（例如你切到別的 App）：什麼都不點
            if (ads.gamePkg.isNotEmpty() && ads.fgPkg.isNotEmpty() && ads.fgPkg != ads.gamePkg) {
                if (notGameSince == 0L) notGameSince = tNow
                nonLevelSince = 0L
                val away = tNow - notGameSince
                // v2.6：停在桌面、商店、瀏覽器（廣告跳過去、遊戲自己當掉）20 秒以上 → 把遊戲叫回來；
                // 前景是別的 App（使用者在用）就照舊等待，不打擾
                if (AdCloser.isHomeOrStore(ads.fgPkg, homePkg) && away > 20_000 && tNow - lastLaunchAt > 45_000 && relaunchAllowed()) {
                    relaunchGame(false, "前景是 ${ads.fgPkg} 已經 ${away / 1000} 秒", gen)
                    notGameSince = 0L; prevSig = null
                    continue
                }
                if (tNow - lastFgWarn > 10_000) { lastFgWarn = tNow; Logger.log("前景是 ${ads.fgPkg}，不是遊戲 → 等待（${away / 1000} 秒）") }
                pauseRecordingFrom(System.nanoTime() - 300_000_000L)
                setBtn("■ 等待")
                prevSig = null
                Thread.sleep(700)
                phases.add(PhaseClock.WAIT, System.currentTimeMillis() - iterT0); phases.flushNoStep()
                continue
            }
            notGameSince = 0L

            beat("截圖")
            val tShot0 = System.currentTimeMillis()
            val s = shoot()
            val tShot = System.currentTimeMillis() - tShot0
            if (s == null) {
                phases.add(PhaseClock.SHOT, System.currentTimeMillis() - iterT0)
                // v2.6：截圖連續失敗不再停止 bot（舊版 5 次就停）：等 2 秒再試，30 次（約 1 分鐘）才停
                failShots++
                if (failShots % 5 == 0) Logger.log("截圖連續失敗 $failShots 次")
                if (failShots >= 30) { stop("連續 30 次截圖失敗"); break }
                if (failShots >= 5) Thread.sleep(2000)
                continue
            }
            failShots = 0
            ads.setScreen((s.img.w * s.k).toInt(), (s.img.h * s.k).toInt())

            // v2.8（12/06 17:42～17:46、18:01～18:05）：Meta 廣告的視窗受保護，截圖全黑；活動事件卻已經說「遊戲在前景」，
            // 舊版當成「非關卡畫面」等了 4～5 分鐘（返回鍵 2 次、重開遊戲都沒解決）。全黑持續 2.5 秒 → 交給廣告處理。
            if (prefs().getBoolean("adClose", true) && AdX.blackout(s.img)) {
                val tb = System.currentTimeMillis()
                if (blackSeenAt == 0L) blackSeenAt = tb
                if (tb - blackSeenAt >= 2500) {
                    step++
                    val gw = ads.gameWindowOnly()
                    if (gw != null) {
                        // v2.10（12/07 log 085107：一開始就全黑，最上層只有遊戲的 Unity 畫面、沒有任何廣告元件；
                        // 12/06 17:42 和 18:01 也一樣，遊戲被關掉重開後才恢復）：遊戲自己的視窗截不到，不是廣告。
                        // 不盲點、不按返回鍵（在遊戲裡亂點、首頁按返回 = 離開對話框），直接把遊戲滑掉重開。
                        Logger.log("#$step 畫面全黑 ${(tb - blackSeenAt) / 1000} 秒，但最上層是遊戲自己的畫面（$gw），沒有廣告 → 遊戲的畫面截不到 截圖=${Logger.saveFrame(step, s.img)}")
                        blackSeenAt = 0L; prevSig = null
                        if (gameBlackRelaunches < 2) {
                            gameBlackRelaunches++
                            Logger.log("=== 遊戲畫面截不到（第 $gameBlackRelaunches 次）→ 把遊戲從最近使用的 App 滑掉、重新開啟（12/06 就是這樣恢復的）")
                            relaunchGame(true, "遊戲畫面截不到（全黑）", gen)
                            nap(8000, gen)
                        } else {
                            stop("遊戲畫面截圖一直全黑，重開遊戲兩次都沒用。請手動把 Vita Mahjong 從最近使用的 App 滑掉、重新打開，再按 ▶（必要時重新允許螢幕擷取）")
                            break
                        }
                        phases.add(PhaseClock.WAIT, tb - iterT0); phases.flushNoStep()
                        continue
                    }
                    Logger.log("#$step 畫面全黑 ${(tb - blackSeenAt) / 1000} 秒（受保護的廣告視窗蓋在遊戲上面；前景：${ads.fgCls.substringAfterLast('.')}）→ 當成廣告處理 截圖=${Logger.saveFrame(step, s.img)}")
                    ads.noteBlackout(tb)
                    blackSeenAt = 0L; prevSig = null
                    phases.add(PhaseClock.WAIT, tb - iterT0); phases.flushNoStep()
                    continue
                }
            } else { blackSeenAt = 0L; gameBlackRelaunches = 0 }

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
                if (changedSamples(ts, fsig) < 6 && nowMs - tapAt < 1500) {
                    unstable++; phases.settleRounds++
                    phases.add(PhaseClock.AFTER_TAP, nowMs - iterT0)     // 等被點的牌真的動起來
                    continue
                }
                tapFocus = null
                if (nowMs - tapAt >= 1500) Logger.log("  點擊後 1.5 秒托盤和那張牌的位置都沒有變化")
            }
            val calm = ps != null && pf != null && sigDiff(ps, sig) <= 4f && changedSamples(pf, fsig) <= 2
            stableRun = if (calm) stableRun + 1 else 0
            val needStable = if (fast) 2 else 1
            val maxWait = if (fast) 15 else 6
            if (stableRun < needStable && unstable < maxWait) {
                unstable++; phases.settleRounds++
                phases.add(PhaseClock.SETTLE, System.currentTimeMillis() - iterT0)
                continue
            }
            phases.add(PhaseClock.POLL, tPoll); phases.add(PhaseClock.SHOT, tShot)
            phases.add(PhaseClock.SETTLE, System.currentTimeMillis() - iterT0 - tPoll - tShot)
            if (stableRun < needStable) Logger.log("  畫面一直在變（${unstable} 輪），照樣判讀")
            unstable = 0
            stableRun = 0

            // ---- Out of space 彈窗（v2.1）：預設按 Restart（偵測按鈕實際位置）；勾選 Revive 且有 Free 標籤時才按 Revive；絕不按 Skip this level
            val oos = phases.time(PhaseClock.POPUP) { Screens.outOfSpace(s.img) }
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

            beat("分析")
            val t0 = System.currentTimeMillis()
            val a = Vision.analyze(s.img)
            val tAnalyze = System.currentTimeMillis() - t0
            phases.add(PhaseClock.ANALYZE, tAnalyze)
            consecutiveErrors = 0
            // v2.8：畫面讀得到的張數＋讀不到但確定在托盤裡的牌
            var trayN = a.tray.size + hiddenTray.size
            emptyStreak = if (a.tiles.isEmpty()) emptyStreak + 1 else 0

            // 失敗彈窗的四張縮小示意牌曾被當成盤面，造成 bot 點到彈窗內部並把
            // 示意牌加進黑名單。正常盤面不會有這個 unit，因此先於任何盤面邏輯處理。
            // v2.7：Out of space 彈窗出現時整個畫面變暗、托盤看不到（[Vision.trayVisible] 對實機彈窗截圖都是 false）。
            // log 085739 08:45:36～08:46:43（使用者回報「偶爾卡住不出牌」）：關卡收尾只剩 4～5 張、牌的間距大，
            // 被判成「示意牌」，托盤明明看得到（2～3 張）仍每 4.7 秒按一次後備 Restart 位置 (360,1015)，卡了 70 秒，
            // 最後真的輸掉。現在看得到托盤就一定不是彈窗。
            val oosPlausible = !a.trayVisible
            if (a.looksLikeOutOfSpace && !oosPlausible && System.currentTimeMillis() - oosIgnoredWarn > 10_000) {
                oosIgnoredWarn = System.currentTimeMillis()
                Logger.log("  （牌的排列像 Out of space 示意牌，但看得到托盤（$trayN/${a.trayCap} 張）→ 不是彈窗，照常出牌）")
            }
            if (a.looksLikeOutOfSpace && oosPlausible) {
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
            var rf = Recognizer.recognize(a)
            val tRec = System.currentTimeMillis() - t1
            phases.add(PhaseClock.RECOG, tRec)

            // v2.7：黑名單（點了沒反應的牌）只在托盤張數或已消對數改變時清掉。舊版「牌數改變就清」：
            // 被點過的卡住的牌會變暗、時而偵測到時而偵測不到，牌數跳動 → 黑名單一直被清掉、同一張卡住的牌一點再點。
            val blackKey = trayN * 1000 + pairs
            if (blackKey != lastCount) black.clear()
            lastCount = blackKey
            // v2.7：同一張牌點了 2 次都沒反應 → 直到再消掉一對（可能把壓住它的牌拿走）之前都不點。
            // log 085739 08:30:10～08:31:20：(416,511) 的 B5 被壓住，被點的那一下會變暗、偵測到的牌數 13↔16 跳動，
            // 舊版每次都把黑名單清掉，同一張牌被點了 17 次，卡了 70 秒。
            if (pairs != stuckPairs) { stuckTaps.clear(); stuckPairs = pairs }
            for ((t, c) in stuckTaps) if (c >= 2 && black.none { it.near(t) }) black.add(t)

            // ---- v2.7 記憶牌：先確認上一輪的翻牌結果
            val memFrame = a.trayVisible && a.tiles.isNotEmpty()     // 非關卡畫面不能拿來核對翻牌
            pendingFlip?.takeIf { memFrame }?.let { f ->
                val i = a.tiles.indices.firstOrNull { a.tiles[it].near(f) }
                if (i == null) {
                    // 翻開後就不見了：剛好和翻開中的那張同種 → 兩張自動消去
                    pairs++; sinceProgress = 0; memTiles.noteOtherTap()
                    Logger.log("  記憶牌 $f 翻開後和翻開中的那張同種，自動消去，已消 $pairs 對")
                } else if (rf.memBack[i]) {
                    black.add(f); memTiles.noteOtherTap()
                    Logger.log("  記憶牌 $f 翻不開（被壓住，會變暗）→ 這次托盤變化前不再點")
                }
            }
            pendingFlip = null
            pendingAuto?.takeIf { memFrame }?.let { (u, o) ->
                val ui = a.tiles.indices.firstOrNull { a.tiles[it].near(u) }
                val oi = a.tiles.indices.firstOrNull { a.tiles[it].near(o) }
                if (ui == null && oi == null) {
                    memTiles.noteAutoPair(u, o); pairs++; sinceProgress = 0
                    Logger.log("  結果：兩張記憶牌自動消去，已消 $pairs 對（托盤 $trayN 張）")
                } else {
                    // 沒有消去：記住的圖案錯了 → 兩個位置都重新記
                    memTiles.forget(u.l, u.t); memTiles.forget(o.l, o.t)
                    Logger.log("  記憶牌：翻開第二張後沒有消去（記錯圖案？）→ 這兩個位置重新記")
                    if (trayModel != null) trayModel = null
                }
            }
            pendingAuto = null
            val memNote = memTiles.apply(rf)

            // ---- 核對上一次點擊的結果
            // v2.11（12/07 09:26:32：點下蜂蜜罐後的下一張截圖是全黑的（螢幕擷取被遮住），托盤「從 2 張變 0 張」被當成
            // 遊戲把蜂蜜罐和金魚草配掉 → 永久記成「N11 ≡ F_snap」，之後蜂蜜罐都被當成金魚草）：
            // 只有看得到關卡托盤、而且不是全黑的截圖才核對；否則保留這一下，等下一張正常的截圖再核對。
            val verifiable = a.trayVisible && !AdX.blackout(s.img)
            if (last != null && !verifiable) Logger.log("  這張截圖看不到關卡托盤（或全黑），先不核對上一下點擊")
            val lt = if (verifiable) last else null
            var tapEffective = false
            var outcome: ExperiencePolicy.TapOutcome? = null
            if (lt != null) {
                // v2.7：只看位置。被點的卡住牌會變暗（使用者 12/06），變暗後常被辨識成別種 → 舊版「同位置且同種」判成
                // 「點到了」，又因為托盤沒變而改用畫面判讀，卻不把它列入黑名單 → 一直點同一張卡住的牌。
                // 點擊成功時托盤一定會 ±1，所以「同位置還有牌＋托盤張數沒變」就是沒反應。
                val stillThere = a.tiles.indices.any { a.tiles[it].near(lt.tile) }
                tapEffective = !(stillThere && trayN == lt.trayN)
                if (stillThere && trayN == lt.trayN) {
                    black.add(lt.tile)
                    val sk = stuckTaps.keys.firstOrNull { it.near(lt.tile) } ?: lt.tile
                    stuckTaps[sk] = (stuckTaps[sk] ?: 0) + 1
                    outcome = ExperiencePolicy.TapOutcome.NO_RESPONSE
                    Logger.log("  結果：上一張沒反應，標記鎖住 ${lt.tile}")
                    // v2.7：被點的卡住牌會變暗一下，多等 0.5 秒再判讀下一步（變暗的牌影響辨識）
                    phases.time(PhaseClock.AFTER_TAP) { Thread.sleep(500) }
                } else {
                    val matched = lt.status == Status.MATCH
                    val expectN = if (matched) lt.trayN - 1 else lt.trayN + 1
                    // v2.8：托盤「看不到的牌」對帳。
                    //  - 放入一張牌：牌已離開盤面、畫面托盤卻沒變多 → 那張牌在托盤裡只是讀不到，記下來（舊版改信畫面 → 再放一張就滿）
                    //  - 比預期多：之前讀不到的牌現在讀得到了，或剛好被配掉（畫面張數沒少）→ 從清單拿掉
                    if (!matched && !stillThere && trayN == lt.trayN && a.trayVisible && hiddenTray.size < 2) {
                        hiddenTray.add(lt.type); trayN++
                        Logger.log("  托盤：${TileBank.name(lt.type)} 已離開盤面，托盤卻讀不到它（畫面 ${a.tray.size} 張）→ 當成在托盤裡（看不到的 ${hiddenTray.size} 張）")
                    } else if (trayN > expectN && hiddenTray.isNotEmpty()) {
                        val k = minOf(trayN - expectN, hiddenTray.size)
                        repeat(k) { hiddenTray.removeAt(hiddenTray.indexOf(lt.type).takeIf { it >= 0 } ?: 0) }
                        trayN -= k
                        Logger.log("  托盤：之前讀不到的牌${if (matched) "被配掉了、或" else ""}現在讀得到了 → 看不到的剩 ${hiddenTray.size} 張")
                    }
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
            if (verifiable) last = null
            if (trayN == 0 && trayModel == null) trayModel = ArrayList()   // 托盤空了就能重新記錄
            if (trayN == 0) badgeTray.clear()

            // 不在關卡畫面（過關、輸了、廣告、選單）：不亂點，每 2 秒存一張圖
            // v2.6：盤面沒有牌、托盤卻「有牌」連續 3 次 → 也當成非關卡畫面。淺色畫面（白色彈窗、廣告結束畫面）會被讀出
            // 假的托盤格（JVM 掃描：全白畫面讀到 4 格），舊版會走到規劃、判「沒有可點的牌」兩次後執行 restart()，
            // 在不認得的畫面上盲點 (668,110) 和 (565,1307)。過關時最後一對飛進托盤的那 1～2 張畫面照舊走規劃。
            // v2.7：看不到托盤 = 不是關卡畫面（結果畫面、首頁、彈窗蓋住、廣告結束畫面）。log 085739 的「過關？」誤判、
            // 在非關卡畫面判讀出幾張「牌」都是這樣來的。關卡中偶爾一幀沒抓到托盤（特效）：要連續 2 次才算。
            val nowL = System.currentTimeMillis()
            noTrayStreak = if (a.trayVisible) 0 else noTrayStreak + 1
            val noTray = !a.trayVisible && (noTrayStreak >= 2 || a.tiles.size < 6 || lastLevelAt == 0L || nowL - lastLevelAt > 5000)
            // v2.7 收尾後備：盤面只剩整張圖片的牌（一般偵測抓不到），托盤看得到 → 直接點它（12/06 杯子蛋糕截圖卡在「等待」）
            if (a.tiles.isEmpty() && a.trayVisible && trayN < a.trayCap - 1 && loneTaps < 6) {
                val lone = Vision.loneTiles(s.img)
                if (lone.size in 1..2) {
                    val r = lone[0]
                    step++; loneTaps++
                    Logger.log("#$step 收尾：一般偵測沒有牌，但盤面有 ${lone.size} 張圖片牌 ${r.joinToString(",", "[", "]")} → 點它（第 $loneTaps 次）截圖=${Logger.saveFrame(step, s.img)}")
                    phases.time(PhaseClock.TAP) { tap((r[0] + r[2]) / 2f * s.k, (r[1] + r[3]) / 2f * s.k) }
                    lastLevelTiles = lone.size; lastLevelAt = nowL; levelTaps++
                    last = null; trayModel = null; prevSig = null
                    Thread.sleep(600)
                    Logger.log("  " + phases.stepReport())
                    continue
                }
            }
            if (noTray || (a.tiles.isEmpty() && (trayN == 0 || emptyStreak >= 3))) {
                phases.flushNoStep(rest = PhaseClock.WAIT)
                startCheck = false
                pauseRecordingFrom(lastGameNs)
                if (nonLevelSince == 0L) { nonLevelSince = System.currentTimeMillis(); nonLevelBacks = 0 }
                if (idle == 0 && lastLevelTiles <= 4) {
                    // v2.7：要是真的玩過的一關（開局 6 張以上、有消過或點過幾次）才算過關；否則是誤判（非關卡畫面讀出幾張牌）
                    if (levelPeak >= 6 && (pairs > 0 || levelTaps >= 3)) {
                        stats.win(); saveLevelNo()
                        Logger.log("=== 過關（離開關卡前只剩 $lastLevelTiles 張牌）：${stats.level?.let { "第 $it 關，" } ?: ""}用時 ${stats.levelMs(System.currentTimeMillis()) / 1000} 秒")
                        Logger.log("  " + phases.levelSummary())
                        Logger.log("  " + phases.runSummary())
                        phases.newLevel()
                        finishRecording(true, "win")
                        postWin = true; primaryTaps = 0; wonLast = true
                        memory.reset()                    // 下一關版面不同
                        memTiles.reset()
                    } else Logger.log("（離開關卡畫面，但這一關最多只有 $levelPeak 張牌、點了 $levelTaps 次 → 不算過關）")
                }
                // v2.9：畫面分類（首頁、離開對話框、關卡選單…），換了畫面就記一行 log
                val scene = Screens.scene(s.img)
                if (scene == Screens.Scene.HOME || scene == Screens.Scene.QUIT || scene == Screens.Scene.OPTIONS) ads.noteGameShown(System.currentTimeMillis())
                if (scene != lastScene) { Logger.log("#$step 畫面：${lastScene?.label ?: "—"} → ${scene.label}"); lastScene = scene }
                // v2.9（使用者 12/07：卡在首頁的「Quit / Are you sure you want to quit?」）：首頁按到系統返回鍵就會跳出來。
                // 只點右上角 X，絕不按 Quit；關卡選單（Options）不是我們打開的 → 也點 X 關掉。
                if ((scene == Screens.Scene.QUIT || scene == Screens.Scene.OPTIONS) && System.currentTimeMillis() - lastDialogX > 1500) {
                    val x = if (scene == Screens.Scene.QUIT) Screens.quitDialog(s.img)!! else Screens.options(s.img)!!.close
                    step++
                    Logger.log("#$step ${scene.label} → 點右上角 X (${x.x},${x.y})${if (scene == Screens.Scene.QUIT) "（不按 Quit）" else ""} 截圖=${Logger.saveFrame(step, s.img)}")
                    tap(x.x * s.k, x.y * s.k)
                    lastDialogX = System.currentTimeMillis(); prevSig = null; idle++
                    setBtn("■ 關對話框")
                    Thread.sleep(1200)
                    continue
                }
                // v2.1：過關後的結果畫面（Brilliant!）、Daily Victories、首頁「Level N」都只有一個主要按鈕 → 按它進下一關。
                // v2.2（測試者 12/04「level 沒有按」）：首頁的橘色「Level N」只要畫面穩定 2 輪就按，不必剛過關（例如從首頁啟動、
                // 或中途回到首頁）；綠色按鈕（結果畫面、OK）不是剛過關時要等 8 輪（約 6 秒以上）才按。
                val now = System.currentTimeMillis()
                val p = if (prefs().getBoolean("autoNext", true)) Screens.primaryButton(s.img) else null
                val allow = p != null && (postWin || scene == Screens.Scene.HOME || (p.kind == Screens.Kind.ORANGE && idle >= 2) || (p.kind == Screens.Kind.GREEN && idle >= 8))
                if (p != null && allow && primaryTaps < 8 && now - lastPrimaryTap > 2500) {
                    step++
                    val fname = Logger.saveFrame(step, s.img)
                    primaryTaps++; lastPrimaryTap = now
                    // v2.7：按鈕上的「Level N」→ 接下來進入的就是第 N 關
                    val lvN = LevelOcr.read(s.img, p.b)
                    if (lvN != null) stats.pendingLevel = lvN
                    Logger.log("#$step 非關卡畫面：按${if (p.kind == Screens.Kind.GREEN) "綠色" else "橘色"}主要按鈕 ${p.b}（第 $primaryTaps 次）" +
                        (if (lvN != null) "，按鈕上是 Level $lvN" else "") + (if (Screens.isHome(s.img)) "（首頁）" else "") + " 截圖=$fname")
                    tap(p.b.cx * s.k, p.b.cy * s.k)
                    prevSig = null
                    idle++
                    setBtn("■ 下一關")
                    Thread.sleep(1500)
                    continue
                }
                // v2.6：非關卡畫面卡住（不認得的彈窗、黑屏、按了 8 次仍進不去）：舊版會一直等下去。
                // 90 秒沒有進展 → 按一次返回鍵（最多 2 次、間隔 90 秒）；之後仍卡住 → 重新開啟遊戲（30 分鐘最多 6 次）。
                // v2.7：遊戲自己的彈窗（「Are you enjoying Vita Mahjong? / Rate Us」）：等 3 輪後點右上角紅色 X；絕不點 Rate Us
                if (p == null && idle >= 3) {
                    val x = Screens.dialogClose(s.img)
                    if (x != null) {
                        val key = (x.x / 16).toLong() * 10_000 + x.y / 16
                        val c = dialogTaps[key] ?: 0
                        if (c < 3) {
                            dialogTaps[key] = c + 1
                            step++
                            Logger.log("#$step 非關卡畫面：遊戲彈窗 → 點右上角的 X (${x.x},${x.y})（第 ${c + 1} 次）截圖=${Logger.saveFrame(step, s.img)}")
                            tap(x.x * s.k, x.y * s.k)
                            prevSig = null; idle++
                            Thread.sleep(1200)
                            continue
                        }
                    }
                }
                val stuckFor = now - maxOf(nonLevelSince, lastPrimaryTap, nonLevelActAt)
                if (stuckFor > 90_000) {
                    step++
                    val fname = Logger.saveFrame(step, s.img)
                    nonLevelActAt = now
                    if (scene == Screens.Scene.HOME || scene == Screens.Scene.QUIT || scene == Screens.Scene.OPTIONS) {
                        // v2.9：首頁按返回鍵 = 跳出「確定要離開遊戲？」；遊戲自己的對話框用 X 關。這裡不按返回鍵
                        Logger.log("#$step 非關卡畫面 ${stuckFor / 1000} 秒沒有進展，畫面是${scene.label} → 不按返回鍵（會跳出離開遊戲對話框）截圖=$fname")
                        if (scene == Screens.Scene.HOME) primaryTaps = 0
                    } else if (nonLevelBacks < 2) {
                        nonLevelBacks++
                        Logger.log("#$step 非關卡畫面 ${stuckFor / 1000} 秒沒有進展 → 按返回鍵（第 $nonLevelBacks 次）截圖=$fname")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    } else if (relaunchAllowed()) {
                        nonLevelBacks = 0
                        Logger.log("#$step 非關卡畫面 ${stuckFor / 1000} 秒沒有進展、返回鍵也沒用 → 重新開啟遊戲 截圖=$fname")
                        relaunchGame(true, "非關卡畫面卡住", gen)
                    } else Logger.log("#$step 非關卡畫面 ${stuckFor / 1000} 秒沒有進展（設定為不自動重開遊戲）截圖=$fname")
                    prevSig = null
                    idle++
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
            nonLevelSince = 0L; nonLevelBacks = 0
            if (lastScene != null && lastScene != Screens.Scene.LEVEL) { Logger.log("畫面：${lastScene!!.label} → 關卡"); lastScene = Screens.Scene.LEVEL }
            if (idle > 0) {
                idle = 0; setBtn("■")
                val wasWin = wonLast || stats.pendingLevel != null
                wonLast = false
                if (wasWin) restarts = 0              // 重開上限是「每一關」[MAX_RESTARTS] 次，不是整段執行累計
                if (wasWin) {
                    // v2.5 D：沒被遊戲確認的線上種類只在那一關用
                    val dropped = TileBank.dropUnverified()
                    if (dropped > 0) {
                        Logger.log("  換關：丟掉 $dropped 個沒被遊戲確認的線上種類（不存檔）")
                        // v2.11（12/07 09:16:49：這一幀剛建立的 N0、N1 馬上被丟掉，規劃卻還用 N0 → 第一步放進托盤的牌之後永遠配不到）：
                        // 丟掉之後重新辨識這一幀
                        Recognizer.reset(); rf = Recognizer.recognize(a)
                    }
                    experience.reset()
                }
                resetLevelState()
                trayModel = if (trayN == 0) ArrayList() else null
                if (wasWin || stats.levelStartMs == 0L) {
                    val prevLv = stats.level
                    stats.newLevel(System.currentTimeMillis()); saveLevelNo()
                    phases.newLevel(); memTiles.reset()
                    levelPeak = 0; levelTaps = 0; loneTaps = 0
                    if (stats.level != prevLv || wasWin) Logger.log("=== 第 ${stats.level ?: "?"} 關開始")
                }
                Logger.log("回到關卡畫面（托盤 $trayN 張）" + if (wasWin) "，新關卡" else "")
            }
            postWin = false; primaryTaps = 0
            lastLevelAt = System.currentTimeMillis()
            if (stats.levelStartMs == 0L) { stats.newLevel(lastLevelAt); levelPeak = 0; levelTaps = 0 }
            if (a.tiles.size > levelPeak) levelPeak = a.tiles.size
            dialogTaps.clear()

            // v2.7：開始時就在關卡中（或按了 ⟳）→ 重開 → 回首頁 → 重新進入：盤面從頭開始、從首頁讀出關卡編號
            // v2.9：不知道第幾關（中途開始）時一定要同步，不看設定
            val doSync = syncRequested || (startCheck && (prefs().getBoolean(SYNC_KEY, true) || stats.level == null))
            startCheck = false
            if (doSync) {
                syncRequested = false
                syncLevel(s.k, gen)
                resetLevelState(); memTiles.reset(); phases.flushNoStep(rest = PhaseClock.WAIT)
                postWin = true; primaryTaps = 0; wonLast = false
                levelPeak = 0; levelTaps = 0
                stats.levelStartMs = 0L
                continue
            }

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

            // ---- v2.7 記憶牌：翻兩張同種自動消去 → 探索還不知道圖案的 → 才交給規劃器
            if (memNote.isNotEmpty()) Logger.log("  $memNote")
            val freeOk = { i: Int -> a.tiles[i].free && black.none { b -> b.near(a.tiles[i]) } }
            val memPick: Pair<Int, String>? = memTiles.pairTap(rf, freeOk, trayN, a.trayCap)
                ?: (if (trayN <= a.trayCap - 2) memTiles.exploreTap(rf, freeOk)?.let { it to "翻開還不知道圖案的記憶牌" } else null)
            if (memPick != null) {
                val t = a.tiles[memPick.first]
                step++
                val wasUp = memTiles.faceUpL >= 0
                val upTile = if (wasUp) a.tiles.firstOrNull { memTiles.isFaceUp(it) } else null
                Logger.log("#$step 牌=${a.tiles.size} 托盤=$trayN/${a.trayCap} 記憶牌：${memPick.second} → 點 $t 截圖=${Logger.saveFrame(step, s.img)}")
                Logger.log("  " + phases.stepReport())
                if (!phases.time(PhaseClock.TAP) { tap(t.cx * s.k, t.cy * s.k) }) { Logger.log("  點擊未送達"); prevSig = null; continue }
                val autoPair = upTile != null && memTiles.knownAt(t.l, t.t) >= 0 && memTiles.knownAt(t.l, t.t) == rf.type[a.tiles.indexOf(upTile)]
                if (autoPair) pendingAuto = upTile!! to t
                else { memTiles.noteFlip(t); pendingFlip = t }
                levelTaps++; sinceProgress = 0
                last = null                                  // 翻牌不進托盤：不能用「托盤 +1」核對
                tapRect = intArrayOf(t.l, t.t, t.r, t.b)
                tapFocus = focusSig(s.img, tapRect); tapAt = System.currentTimeMillis()
                prevSig = null; prevFocus = null; stableRun = 0
                phases.time(PhaseClock.AFTER_TAP) { Thread.sleep(POST_TAP_MS + if (autoPair) 400 else 150) }
                continue
            }

            step++
            beat("規劃")
            val t2 = System.currentTimeMillis()
            val plan = try {
                Planner.hiddenTray = hiddenTray.toList()
                Planner.planWithMemory(rf, black, trayModel, rechecks, if (useMemory) memory.view(a) else null, step.toLong(), guide = guide)
            } catch (e: Throwable) {
                // 規劃器本身出錯：記錄下來重試，絕不當成死局
                Logger.log("規劃例外：" + e.stackTraceToString().take(1500))
                Plan(Status.RECHECK, null, -1, "規劃例外，重新截圖", "")
            }
            val tPlan = System.currentTimeMillis() - t2
            phases.add(PhaseClock.PLAN, tPlan)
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
            val fname = phases.time(PhaseClock.LOG) { Logger.saveFrame(step, s.img) }
            val nowStep = System.currentTimeMillis()
            val gap = if (stepStart > 0) nowStep - stepStart else 0L
            stepStart = nowStep
            Logger.log("#$step 牌=${a.tiles.size}（格點補 ${a.tiles.size - a.seeds}） 托盤=$trayN unit=${a.unit} 分析=${tAnalyze}ms 辨識=${tRec}ms 規劃=${tPlan}ms 間隔=${gap}ms 截圖=$fname")
            Logger.log("  " + phases.stepReport())
            if (step % 50 == 0) Logger.log("  ★ " + phases.runSummary())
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
                // v2.6：盤面一張牌都沒有時絕不執行 restart()（固定座標的盲點；見上面 emptyStreak 的說明）
                if ((deadStreak >= need || stuckTooLong) && plan.status != Status.NO_TILES && a.tiles.isNotEmpty()) {
                    if (plan.status == Status.NO_SAFE_MOVE && deadStreak >= need) {
                        val conf = ExperiencePolicy.deadConfident(plan, rf, deadStreak, memOn)
                        val credit = experience.confirmDead(stateKey, conf)
                        Logger.log("  經驗圖：" + (credit?.let { "確認死局，${it.note}；${experience.summary()}" }
                            ?: "死局不寫入（低信心：托盤 ${plan.trayNote}、版面記憶${if (memOn) "在用" else "停用"}）"))
                    }
                    if (restarts >= MAX_RESTARTS) { stop("同一關已重開 $MAX_RESTARTS 次仍未過關"); break }
                    restarts++
                    Logger.log("  ${if (deadStreak >= 2) "確認沒有安全的步" else "連續 $sinceProgress 輪沒有進展"}：托盤=${plan.tray.joinToString(",", "[", "]") { TileBank.name(it) }}，本局已消 $pairs 對，第 $restarts 次重開")
                    Logger.saveImg(s.img, "dead", full = true)     // v2.8：重開前的盤面（原尺寸、不會被一般截圖的上限刪掉）
                    restart(s.k)
                    resetLevelState()
                }
                continue
            }
            deadStreak = 0
            val pickIdx0 = a.tiles.indexOf(pick)
            if (pickIdx0 >= 0 && rf.memBack[pickIdx0]) {
                // v2.7：規劃器選了背面的記憶牌（已知圖案）：第一下只會翻開，下一輪它是翻開的牌，再點才送進托盤
                if (!phases.time(PhaseClock.TAP) { tap(pick.cx * s.k, pick.cy * s.k) }) { prevSig = null; continue }
                memTiles.noteFlip(pick); pendingFlip = pick
                Logger.log("  （這是背面的記憶牌：這一下只會翻開，下一步再點）")
                last = null; levelTaps++
                tapRect = intArrayOf(pick.l, pick.t, pick.r, pick.b)
                tapFocus = focusSig(s.img, tapRect); tapAt = System.currentTimeMillis()
                prevSig = null; prevFocus = null; stableRun = 0
                phases.time(PhaseClock.AFTER_TAP) { Thread.sleep(POST_TAP_MS + 150) }
                continue
            }
            if (!memTiles.isFaceUp(pick)) memTiles.noteOtherTap()   // 點了別的牌：翻開的記憶牌會翻回去
            if (!phases.time(PhaseClock.TAP) { tap(pick.cx * s.k, pick.cy * s.k) }) {
                // 觸控／系統手勢可能取消 dispatchGesture。下一輪不把它算成一次選牌，
                // 也不會污染托盤模型或把正常牌列進黑名單。
                Logger.log("  點擊未送達，保留盤面等待重試")
                prevSig = null
                continue
            }
            rechecks = 0; levelTaps++
            if (memTiles.isFaceUp(pick)) memTiles.noteOtherTap()    // 翻開的記憶牌被送進托盤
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
            phases.time(PhaseClock.AFTER_TAP) { Thread.sleep(POST_TAP_MS) }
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
