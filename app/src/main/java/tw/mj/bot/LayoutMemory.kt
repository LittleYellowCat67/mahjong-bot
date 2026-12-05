package tw.mj.bot

import kotlin.math.abs

/**
 * 版面記憶（v2.1）：同一關重開後「牌的位置與疊法」不變，只有牌種重新洗牌（已由 log 驗證：
 * log 中同一關 32 次嘗試的開局 19 張位置一致）。bot 每次重開都會看到更深的牌，
 * 把「哪個位置有牌、拿掉哪一張之後露出哪一張」記下來，之後的嘗試就知道蓋住的牌在哪裡、被誰擋住，
 * 規劃時把它們當成「種類未知的牌」加進去（[Planner.planWithMemory] 依「每種牌偶數張」抽樣牌種）。
 *
 * 只影響「挑哪一步」：實際能點的仍只有畫面上可點的牌；記憶錯了最多是選得比較差，不會點到不能點的牌。
 * 純 Kotlin，可在 JVM 測試（模擬器與 log 重播）。
 */
class LayoutMemory {
    class Entry(val l: Int, val t: Int, val r: Int, val b: Int, val depth: Int) {
        /** 壓住或擋住它的牌（記憶中的索引） */
        val above = HashSet<Int>()
        fun at(x: Int, y: Int) = abs(l - x) <= 6 && abs(t - y) <= 6
    }

    /** 規劃用：畫面上的牌（前 [visible] 張，與 Analysis.tiles 同一批物件）＋記得但看不到的牌 */
    class View(val tiles: List<Tile>, val visible: Int, val note: String)

    val entries = ArrayList<Entry>()
    private var sig: List<Pair<Int, Int>> = emptyList()
    /** 這個版面已經開始過幾次嘗試（含這一次） */
    var attempts = 0; private set
    private var active = false
    private val removed = HashSet<Int>()
    private var prevTiles: List<Tile> = emptyList()
    private var prevIds = IntArray(0)

    fun reset() { entries.clear(); sig = emptyList(); attempts = 0; active = false; removed.clear(); prevTiles = emptyList(); prevIds = IntArray(0) }

    /** v2.5：上一個盤面每張牌對應的位置編號（[entries] 的索引；經驗圖、模擬器版面用） */
    val lastIds: IntArray get() = prevIds
    /** v2.5：這次嘗試正在記錄／使用（沒有被 [suspend]） */
    val isActive: Boolean get() = active
    /** v2.5：這次嘗試已經拿走的位置 */
    val removedIds: Set<Int> get() = removed

    /** 這次嘗試之後不再學習／使用（例如 Revive 改變了盤面、或 bot 從關卡中途開始）。 */
    fun suspend() { active = false }

    /**
     * 一次嘗試的第一個盤面（托盤空、剛重開或新關卡）。開局位置和記憶的版面相同就沿用，否則清掉重來。
     * 回傳 log 用的說明。
     */
    fun startAttempt(a: Analysis): String {
        val s = a.tiles.map { it.l to it.t }
        val same = sig.isNotEmpty() && s.size >= 6 && abs(s.size - sig.size) <= 2 &&
            s.count { p -> sig.any { abs(it.first - p.first) <= 6 && abs(it.second - p.second) <= 6 } } >= 0.9f * maxOf(s.size, sig.size)
        val note = if (same) "同一關第 ${attempts + 1} 次嘗試，記得 ${entries.size} 個位置" else {
            val had = entries.size
            reset(); sig = s
            if (had > 0) "開局位置不同（換關或不是開局），版面記憶清除" else "開始記錄版面"
        }
        attempts++
        active = true
        removed.clear(); prevTiles = emptyList(); prevIds = IntArray(0)
        observe(a, null, false)
        return note
    }

    /**
     * 每個分析過的盤面呼叫一次。[tapped] 是上一步點的牌（上一張畫面的 Tile 物件），[effective] = 點擊有反應（牌被拿走）。
     */
    fun observe(a: Analysis, tapped: Tile?, effective: Boolean) {
        if (!active) return
        var revealer = -1
        if (tapped != null && effective) {
            val k = prevTiles.indexOfFirst { it === tapped }
            if (k >= 0 && prevIds[k] >= 0) { removed.add(prevIds[k]); revealer = prevIds[k] }
        }
        val before = prevIds.filter { it >= 0 }.toHashSet()
        val ids = IntArray(a.tiles.size)
        val used = HashSet<Int>()
        for ((i, t) in a.tiles.withIndex()) {
            // 同一位置（±6 px）可能疊了好幾張：取這次嘗試還沒被拿走、最上面（depth 最小）的那張
            var id = -1; var best = Int.MAX_VALUE
            for ((e, en) in entries.withIndex()) if (en.at(t.l, t.t) && e !in removed && e !in used && en.depth < best) { best = en.depth; id = e }
            if (id < 0) {
                val depth = entries.count { it.at(t.l, t.t) }
                entries.add(Entry(t.l, t.t, t.r, t.b, depth)); id = entries.size - 1
            }
            // 上一張畫面沒有、拿掉某張之後才出現 → 被那張擋住
            if (revealer >= 0 && id !in before && id != revealer) entries[id].above.add(revealer)
            used.add(id); ids[i] = id
        }
        for ((i, t) in a.tiles.withIndex()) for (j in t.coverers) if (j < ids.size && ids[j] != ids[i]) entries[ids[i]].above.add(ids[j])
        prevTiles = a.tiles; prevIds = ids
    }

    /**
     * 規劃用的完整牌表：畫面上的牌 + 記憶中這次嘗試還沒拿走、但現在看不到的牌（一律視為被壓住）。
     * 沒有額外資訊（第一次嘗試、或記憶停用）時回傳 null。
     */
    fun view(a: Analysis, maxTiles: Int = 63): View? {
        if (!active || attempts < 2 || prevTiles !== a.tiles) return null
        val visibleIds = prevIds
        val shown = visibleIds.filter { it >= 0 }.toHashSet()
        val hidden = entries.indices.filter { it !in removed && it !in shown }
        if (hidden.isEmpty()) return null
        val present = HashSet<Int>(shown); present.addAll(hidden)
        // 牌數上限（搜尋用 64 位元遮罩）：先放上面壓著的牌少的
        val pick = hidden.sortedBy { e -> entries[e].above.count { it in present } }.take(maxOf(0, maxTiles - a.tiles.size))
        val index = HashMap<Int, Int>()
        visibleIds.forEachIndexed { i, e -> if (e >= 0) index[e] = i }
        pick.forEachIndexed { k, e -> index[e] = a.tiles.size + k }
        val all = ArrayList<Tile>(a.tiles)
        val u = a.unit
        val pos = a.tiles.map { it.l to it.t } + pick.map { entries[it].l to entries[it].t }
        fun side(x: Int, y: Int, dir: Int): Boolean {
            val sl = x + dir * Vision.PITCH * u
            return pos.any { (px, py) -> abs(py - y) <= 0.15f * u && abs(px - sl) <= 0.2f * u }
        }
        for (e in pick) {
            val en = entries[e]
            val t = Tile(en.l, en.t, en.r, en.b, side(en.l, en.t, -1), side(en.l, en.t, +1))
            t.covered = true
            for (o in en.above) index[o]?.let { t.coverers.add(it) }
            if (t.coverers.isEmpty()) t.coverUnknown = true
            all.add(t)
        }
        return View(all, a.tiles.size, "版面記憶：第 ${attempts} 次嘗試，另有 ${pick.size} 張看不到的牌（記得 ${entries.size} 個位置）")
    }
}
