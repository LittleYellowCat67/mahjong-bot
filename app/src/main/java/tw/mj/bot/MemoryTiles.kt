package tw.mj.bot

import kotlin.math.abs

/**
 * v2.7：記憶牌（使用者 12/06 規格與截圖）。純 Kotlin，可在 JVM 測試。
 *
 * 遊戲規則（使用者描述）：
 *  - 記憶牌背面是一整片深紅色（實測牌面平均約 RGB 130,26,27）。可點時點一下會翻面，翻開的圖案永遠一樣；翻開時再點一次才放進托盤。
 *  - 有一張翻開時，再翻開另一張「相同」的記憶牌，兩張會自動放進托盤消掉。
 *  - 有一張翻開時，對其他任何牌做操作（不論有沒有放進托盤），翻開的記憶牌會翻回去（上一條除外）。
 *
 * 我們的決定（記在開發日誌）：
 *  - 看過的圖案依位置記住（記憶牌不會移動）；被壓住的記憶牌只看得到一部分紅色，當成未知。
 *  - 「翻開同一種的第二張自動消去」只在托盤至少空 2 格時使用（使用者推測托盤已有 3 張時不會放上去；寧可保守）。
 *  - 探索（翻開一張還不知道圖案的可點記憶牌）不動托盤、沒有風險，只花一次點擊 → 有未知的可點記憶牌就先翻。
 *  - 已知圖案、背面朝上的記憶牌交給一般規劃器當成那一種牌；規劃器選到它時，bot 先翻開（一次點擊），下一輪它就是普通的牌。
 *  - 背面彼此長得一樣：絕不能用「看起來一樣」把兩張背面當成一對（v2.6 會把背面聚成線上種類並配對）。
 */
class MemoryTiles {
    class Known(val l: Int, val t: Int, val cls: Int)
    private val known = ArrayList<Known>()
    /** 我們翻開、還沒翻回去的那張（位置） */
    var faceUpL = -1; private set
    var faceUpT = -1; private set
    /** 統計（log） */
    var flips = 0; private set
    var autoPairs = 0; private set

    val knownCount: Int get() = known.size

    fun reset() { known.clear(); faceUpL = -1; faceUpT = -1; flips = 0; autoPairs = 0 }

    private fun near(l: Int, t: Int, l2: Int, t2: Int) = abs(l - l2) <= 14 && abs(t - t2) <= 14
    fun knownAt(l: Int, t: Int): Int = known.firstOrNull { near(it.l, it.t, l, t) }?.cls ?: -1
    fun isFaceUp(tile: Tile) = faceUpL >= 0 && near(tile.l, tile.t, faceUpL, faceUpT)

    /** 點了一張記憶牌（翻開） */
    fun noteFlip(tile: Tile) { faceUpL = tile.l; faceUpT = tile.t; flips++ }
    /** 這個位置記的圖案不可靠（翻第二張沒消去）：忘掉，重新記 */
    fun forget(l: Int, t: Int) { known.removeAll { near(it.l, it.t, l, t) } }
    /** 點了其他牌：翻開的記憶牌會翻回去 */
    fun noteOtherTap() { faceUpL = -1; faceUpT = -1 }
    /** 翻開第二張同種 → 兩張自動消去 */
    fun noteAutoPair(a: Tile, b: Tile) {
        known.removeAll { near(it.l, it.t, a.l, a.t) || near(it.l, it.t, b.l, b.t) }
        faceUpL = -1; faceUpT = -1; autoPairs++
    }

    /**
     * 每一幀：記下翻開那張的圖案；把已知圖案的背面牌換成那一種給規劃器用。回傳 log 說明（沒有記憶牌時空字串）。
     */
    fun apply(rf: RecFrame): String {
        val tiles = rf.a.tiles
        if (faceUpL >= 0) {
            val i = tiles.indexOfFirst { near(it.l, it.t, faceUpL, faceUpT) }
            when {
                i < 0 -> { faceUpL = -1; faceUpT = -1 }                    // 那張不見了（被送進托盤）
                rf.memBack[i] -> { faceUpL = -1; faceUpT = -1 }            // 又翻回背面
                rf.type[i] >= 0 && knownAt(tiles[i].l, tiles[i].t) < 0 -> known.add(Known(tiles[i].l, tiles[i].t, rf.type[i]))
            }
        }
        var backs = 0; var subst = 0
        for (i in tiles.indices) {
            if (!rf.memBack[i]) continue
            backs++
            val c = knownAt(tiles[i].l, tiles[i].t)
            if (c >= 0) { rf.type[i] = c; subst++ }
        }
        // 已經消掉的位置（畫面上沒有牌了）不再記
        known.removeAll { k -> tiles.none { near(it.l, it.t, k.l, k.t) } }
        if (backs == 0 && known.isEmpty()) return ""
        return "記憶牌：背面 $backs 張（已知圖案 $subst）" + (if (faceUpL >= 0) "，翻開中 ($faceUpL,$faceUpT)" else "") +
            "；已記住 ${known.size} 個位置" + known.joinToString(" ", " [", "]") { "(${it.l},${it.t})=${TileBank.name(it.cls)}" }
    }

    /**
     * 兩張同種的可點記憶牌（一張翻開中、或兩張都是背面）：翻開第二張就自動消去。托盤至少要空 2 格。
     * 回傳要點的那一張（索引）；兩張都是背面時先回傳第一張（翻開），下一輪再回傳第二張。
     */
    fun pairTap(rf: RecFrame, free: (Int) -> Boolean, trayN: Int, cap: Int): Pair<Int, String>? {
        if (trayN > cap - 2) return null
        val tiles = rf.a.tiles
        val up = if (faceUpL >= 0) tiles.indexOfFirst { near(it.l, it.t, faceUpL, faceUpT) } else -1
        if (up >= 0 && !rf.memBack[up] && rf.type[up] >= 0) {
            val c = rf.type[up]
            val other = tiles.indices.firstOrNull { it != up && rf.memBack[it] && free(it) && knownAt(tiles[it].l, tiles[it].t) == c }
            if (other != null) return other to "翻開第二張 ${TileBank.name(c)}（和翻開中的 ${tiles[up]} 同種，自動消去）"
        }
        val backs = tiles.indices.filter { rf.memBack[it] && free(it) && knownAt(tiles[it].l, tiles[it].t) >= 0 }
        for (x in backs) for (y in backs) {
            if (y <= x) continue
            if (knownAt(tiles[x].l, tiles[x].t) == knownAt(tiles[y].l, tiles[y].t))
                return x to "翻開 ${tiles[x]}（和 ${tiles[y]} 都是 ${TileBank.name(knownAt(tiles[x].l, tiles[x].t))}，下一步翻第二張自動消去）"
        }
        return null
    }

    /** 還不知道圖案的可點記憶牌（探索用；最上面、最左邊的先） */
    fun exploreTap(rf: RecFrame, free: (Int) -> Boolean): Int? {
        val tiles = rf.a.tiles
        return tiles.indices.filter { rf.memBack[it] && free(it) && knownAt(tiles[it].l, tiles[it].t) < 0 }
            .minWithOrNull(compareBy({ tiles[it].t }, { tiles[it].l }))
    }

    companion object {
        /**
         * 牌面是不是記憶牌背面：看得到的格子裡 ≥ 80% 是深紅色（R 60～210、G、B < 80、R ≥ 2.2×G），而且紅色均勻。
         * 被按住時牌會變暗（使用者：卡住的牌按下去亮度變低）：R 下限放到 60。
         */
        fun isBack(f: Face): Boolean {
            val cells = Face.W * Face.H
            var vis = 0; var red = 0; var rs = 0L; var rss = 0L
            for (k in 0 until cells) {
                if (f.vis != null && !f.vis[k]) continue
                vis++
                val r = f.v[k * 3]; val g = f.v[k * 3 + 1]; val b = f.v[k * 3 + 2]
                if (r in 60..210 && g < 80 && b < 80 && r >= 2.2f * g) { red++; rs += r; rss += r.toLong() * r }
            }
            if (vis < cells / 5 || red < 0.8f * vis) return false
            val mean = rs.toFloat() / red
            val sd = kotlin.math.sqrt((rss.toFloat() / red - mean * mean).coerceAtLeast(0f))
            return sd < 28f
        }
    }
}
