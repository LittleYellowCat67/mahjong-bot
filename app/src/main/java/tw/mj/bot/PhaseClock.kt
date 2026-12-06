package tw.mj.bot

/**
 * v2.7：一輪循環中各階段的耗時（使用者：要能看出瓶頸）。純 Kotlin。
 *
 * 主迴圈把每段工作包在 [time] 裡（或用 [add] 直接記毫秒）。每一步（兩次點擊之間）結束時呼叫 [stepReport]
 * 取得這一步的分配（毫秒與百分比），同時累加到整關與整次執行的統計；[summary] 給出累計的排行。
 * 階段名稱固定、依 [ORDER] 排列，log 好比較。
 */
class PhaseClock {
    companion object {
        const val POLL = "輪詢間隔"
        const val SHOT = "截圖"
        const val SETTLE = "等畫面穩定"
        const val POPUP = "彈窗檢查"
        const val ANALYZE = "分析"
        const val RECOG = "辨識"
        const val PLAN = "規劃"
        const val TAP = "點擊"
        const val AFTER_TAP = "點擊後等待"
        const val LOG = "記錄存圖"
        const val AD = "廣告"
        const val WAIT = "非關卡等待"
        const val OTHER = "其他"
        val ORDER = listOf(POLL, SHOT, SETTLE, POPUP, ANALYZE, RECOG, PLAN, TAP, AFTER_TAP, LOG, AD, WAIT, OTHER)
    }

    private val step = LinkedHashMap<String, Long>()
    private val level = LinkedHashMap<String, Long>()
    private val run = LinkedHashMap<String, Long>()
    private var stepStart = System.currentTimeMillis()
    private var levelSteps = 0
    private var runSteps = 0
    /** 這一步裡等畫面穩定的輪數 */
    var settleRounds = 0

    fun add(name: String, ms: Long) {
        if (ms <= 0) return
        step[name] = (step[name] ?: 0L) + ms
    }

    inline fun <T> time(name: String, block: () -> T): T {
        val t0 = System.currentTimeMillis()
        try { return block() } finally { add(name, System.currentTimeMillis() - t0) }
    }

    private fun fmt(m: Map<String, Long>, total: Long, minPct: Int = 0): String {
        if (total <= 0) return "-"
        return ORDER.filter { (m[it] ?: 0L) > 0 }.mapNotNull { k ->
            val v = m[k]!!; val pct = (v * 100 / total).toInt()
            if (pct < minPct) null else "$k ${v}ms(${pct}%)"
        }.joinToString("、")
    }

    /** 結束一步：回傳這一步的分配（含「其他」= 沒被包到的時間），並累加到整關與整次執行 */
    fun stepReport(now: Long = System.currentTimeMillis()): String {
        val total = (now - stepStart).coerceAtLeast(1)
        val known = step.values.sum()
        if (total > known) step[OTHER] = (step[OTHER] ?: 0L) + (total - known)
        val out = "耗時 ${total}ms：" + fmt(step, total) + (if (settleRounds > 0) "（穩定判斷 $settleRounds 輪）" else "")
        for ((k, v) in step) { level[k] = (level[k] ?: 0L) + v; run[k] = (run[k] ?: 0L) + v }
        levelSteps++; runSteps++
        step.clear(); settleRounds = 0; stepStart = now
        return out
    }

    /** 不算成一步：把目前累積的時間併到整關／整次執行（例如廣告、非關卡畫面） */
    fun flushNoStep(now: Long = System.currentTimeMillis(), rest: String = OTHER) {
        val total = now - stepStart
        val known = step.values.sum()
        if (total > known) step[rest] = (step[rest] ?: 0L) + (total - known)
        for ((k, v) in step) { level[k] = (level[k] ?: 0L) + v; run[k] = (run[k] ?: 0L) + v }
        step.clear(); settleRounds = 0; stepStart = now
    }

    fun levelSummary(): String {
        val t = level.values.sum()
        return "本關 $levelSteps 步、${t / 1000}s，平均每步 ${if (levelSteps > 0) t / levelSteps else 0}ms：" + fmt(level, t, 1)
    }

    fun runSummary(): String {
        val t = run.values.sum()
        return "累計 $runSteps 步、${t / 1000}s：" + fmt(run, t, 1)
    }

    fun newLevel() { level.clear(); levelSteps = 0 }
    fun resetRun() { level.clear(); run.clear(); step.clear(); levelSteps = 0; runSteps = 0; settleRounds = 0; stepStart = System.currentTimeMillis() }
}

/**
 * v2.7：資訊面板的統計（目前第幾關、這關時間、總執行時間、廣告總時間）。純 Kotlin。
 * 關卡編號：從首頁／過關畫面按鈕上的「Level N」讀（[LevelOcr]）；讀不到時過關後 +1；使用者也可在 App 裡設定。
 */
class RunStats {
    var level: Int? = null
    /** 按下「Level N」時讀到的 N：下一個新關卡就是這一關 */
    var pendingLevel: Int? = null
    var levelStartMs = 0L
    var runStartMs = 0L
    var runAccumMs = 0L
    var adMs = 0L
    var ads = 0
    var attempts = 0
    var wins = 0
    var pairs = 0
    var running = false
    var state = ""

    fun start(now: Long) { running = true; runStartMs = now }
    fun stop(now: Long) { if (running) runAccumMs += now - runStartMs; running = false }
    fun runMs(now: Long) = runAccumMs + if (running) now - runStartMs else 0L
    fun levelMs(now: Long) = if (levelStartMs > 0) now - levelStartMs else 0L

    /** 新關卡開始（不是同一關重開） */
    fun newLevel(now: Long) {
        level = pendingLevel ?: level
        pendingLevel = null
        levelStartMs = now; attempts = 1; pairs = 0
    }
    fun win() { wins++; if (pendingLevel == null) level = level?.plus(1) }

    fun panel(now: Long): String {
        fun t(ms: Long): String {
            val s = ms / 1000
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
        val lv = level?.let { "第 $it 關" } ?: "第 ? 關"
        return "$lv  ${t(levelMs(now))}" + (if (attempts > 1) "（第 $attempts 次）" else "") + "\n" +
            "總時間 ${t(runMs(now))}\n" +
            "廣告 ${t(adMs)}（$ads 次）" + (if (state.isNotEmpty()) "\n$state" else "")
    }
}
