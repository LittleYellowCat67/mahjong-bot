package tw.mj.bot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.abs

/**
 * 托盤規則：點一張可點的牌 → 進托盤；托盤裡有同種牌就一起消掉。
 * 托盤 4 格，第 4 格被不同的牌塞滿就輸，所以單牌最多只能同時放 3 張。
 *
 * 1. 圖庫：每看到一張完整的牌，就記下它的牌面（重開關卡也保留，牌的圖案不會變）。
 * 2. 被壓住的牌：只拿「看得到的那一塊」和圖庫比對，猜出是哪一種。
 * 3. 往後模擬幾步（DFS）：拿掉壓在上面的牌 → 下面的牌變可點；拿掉左右鄰居 → 被夾住的牌變可點。
 *    挑「消掉最多對、托盤留最少單牌」的第一步。
 */
class Plan(val tile: Tile?, val type: Int, val why: String, val detail: String)

object Planner {
    private const val SLOTS = 4
    private const val DEPTH = 8
    private const val NODE_CAP = 350_000
    // 被遮住的牌只供前瞻搜尋使用；猜錯的代價遠高於少看幾步，因此比完整牌更嚴格。
    private const val GUESS_MAX = 19f
    private const val GUESS_MARGIN = 8f
    private const val NEW_CONFIRM = 12f

    /** 同類牌保留多個乾淨樣本，避免單一截圖的陰影或裁切主導之後的比對。 */
    private class LibEntry(val type: Int, val sym: Feat, val face: IntArray) {
        val samples = arrayListOf(sym)
    }
    private val lib = ArrayList<LibEntry>()

    val libSize: Int get() = lib.size

    fun resetLibrary() = synchronized(lib) {
        lib.clear()
        pending.clear()
        pendingNext.clear()
    }

    /** 圖庫縮圖表（匯出 log 時一起存，方便核對種類有沒有分錯）。 */
    fun libSheet(): Bitmap? = synchronized(lib) {
        if (lib.isEmpty()) return null
        val sc = 3; val cw = Vision.GW * sc; val ch = Vision.GH * sc + 30
        val cols = 8; val rows = (lib.size + cols - 1) / cols
        val b = Bitmap.createBitmap(cols * cw, rows * ch, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.DKGRAY)
        val p = Paint().apply { color = Color.WHITE; textSize = 24f; isAntiAlias = true }
        for ((k, e) in lib.withIndex()) {
            val ox = (k % cols) * cw; val oy = (k / cols) * ch
            for (y in 0 until Vision.GH) for (x in 0 until Vision.GW) {
                val o = (y * Vision.GW + x) * 3
                if (o + 2 >= e.face.size) continue
                val col = Color.rgb(e.face[o], e.face[o + 1], e.face[o + 2])
                for (dy in 0 until sc) for (dx in 0 until sc) b.setPixel(ox + x * sc + dx, oy + y * sc + dy, col)
            }
            c.drawText("#${e.type}", ox + 4f, oy + Vision.GH * sc + 24f, p)
        }
        b
    }

    private fun overlap(a: Tile, b: Tile) = a.l < b.r && b.l < a.r && a.t < b.b && b.t < a.b

    /** 待確認的新種類：同一位置連續兩次分析都看到一樣的圖案才加入圖庫（排除消除特效、教學文字蓋住的畫面） */
    private var pending = ArrayList<Tile>()
    private var pendingNext = ArrayList<Tile>()

    private fun dist(e: LibEntry, f: Feat): Float = e.samples.minOf { Vision.dist(it, f) }

    private data class Nearest(val type: Int, val distance: Float, val runnerUp: Float)

    /**
     * 最近類別不足以代表「同一張牌」：三筒和五筒都可能以同一個類別為最近。
     * 除了絕對距離，也要求和第二名有足夠差距；否則回傳 null，讓規劃器保守停下。
     */
    private fun uniqueMatch(f: Feat): Nearest? {
        var best = Float.MAX_VALUE; var type = -1; var second = Float.MAX_VALUE
        for (e in lib) {
            val d = dist(e, f)
            if (d < best) { second = best; best = d; type = e.type }
            else if (d < second) second = d
        }
        if (type < 0 || best >= Vision.MATCH) return null
        if (second < Float.MAX_VALUE && second - best < Vision.MATCH_MARGIN) return null
        return Nearest(type, best, second)
    }

    /** 只用於 log，保留最接近的候選，即使它還不夠可信。 */
    private fun nearest(f: Feat): Nearest {
        var best = Float.MAX_VALUE; var type = -1; var second = Float.MAX_VALUE
        for (e in lib) {
            val d = dist(e, f)
            if (d < best) { second = best; best = d; type = e.type }
            else if (d < second) second = d
        }
        return Nearest(type, best, second)
    }

    private fun remember(e: LibEntry, f: Feat) {
        // 收集有限個互補樣本；非常接近的連續畫面不重複存，避免圖庫越跑越大。
        if (e.samples.size < 8 && e.samples.all { Vision.dist(it, f) > 5f }) e.samples.add(f)
    }

    /** 完整的牌 → 圖庫種類；沒見過的要連續兩次看到才新增，這一輪回傳 -1（不參與規劃）。 */
    private fun libType(t: Tile): Int {
        val f = t.feat ?: return -1
        val hit = uniqueMatch(f)
        if (hit != null) {
            lib.firstOrNull { it.type == hit.type }?.let { remember(it, f) }
            return hit.type
        }
        pendingNext.add(t)
        // 同一畫面連續兩輪都看見的未知圖案，才建立新類別。這避免消除特效、
        // 被遮住的半張牌或陰影被永久寫進圖庫。
        val seen = pending.any { it.near(t) && Vision.dist(it.feat, f) < NEW_CONFIRM }
        if (!seen) return -1
        val id = lib.size
        lib.add(LibEntry(id, f, t.face))
        return id
    }

    /** 被壓住的牌：只比對看得到的格子。回傳 (種類, 距離)，猜不出來回傳 -1。 */
    private fun guess(t: Tile): Pair<Int, Float> {
        val cells = t.vis.count { it }
        if (cells < 0.2f * t.vis.size || t.face.isEmpty()) return -1 to 0f
        var b1 = Float.MAX_VALUE; var t1 = -1; var b2 = Float.MAX_VALUE
        for (e in lib) {
            if (e.face.size != t.face.size) continue
            var s = 0L
            for (c in t.vis.indices) {
                if (!t.vis[c]) continue
                val o = c * 3
                s += abs(t.face[o] - e.face[o]) + abs(t.face[o + 1] - e.face[o + 1]) + abs(t.face[o + 2] - e.face[o + 2])
            }
            val d = s.toFloat() / (cells * 3)
            if (d < b1) { b2 = b1; b1 = d; t1 = e.type } else if (d < b2) b2 = d
        }
        return if (t1 >= 0 && b1 < GUESS_MAX && b2 - b1 >= GUESS_MARGIN) t1 to b1 else -1 to b1
    }

    /**
     * @param trayModel bot 自己記錄的托盤內容（每次點牌後更新）；張數和畫面上一致時優先採用，
     *                  因為托盤的牌比較小，用畫面比對容易認錯。
     */
    fun plan(a: Analysis, black: List<Tile>, trayModel: List<Int>?): Plan = synchronized(lib) {
        val tiles = a.tiles.take(63)
        val n = tiles.size

        // 1. 種類：完整的牌查圖庫；被壓住的牌用部分比對猜
        val type = IntArray(n) { -1 }
        val guessed = BooleanArray(n)
        pendingNext = ArrayList()
        for (i in 0 until n) if (!tiles[i].covered) type[i] = libType(tiles[i])
        pending = pendingNext
        val guessLog = StringBuilder()
        for (i in 0 until n) if (tiles[i].covered) {
            val (g, d) = guess(tiles[i])
            if (g >= 0) { type[i] = g; guessed[i] = true; guessLog.append(" (${tiles[i].l},${tiles[i].t})=#$g/%.0f".format(d)) }
        }

        val trayVision = ArrayList<Int>()
        val trayLog = StringBuilder()
        for ((k, s) in a.tray.withIndex()) {
            val close = nearest(s.feat)
            val hit = uniqueMatch(s.feat)
            val t = hit?.type ?: 1000 + k
            if (hit != null) {
                trayLog.append(" 第${s.index + 1}格→#${hit.type}/%.1f".format(hit.distance))
            } else {
                val cand = if (close.type >= 0) "#${close.type}/%.1f".format(close.distance) else "無樣本"
                trayLog.append(" 第${s.index + 1}格→?($cand)")
            }
            // 不確定的托盤牌一律視為不同種類。舊版會把兩張「看起來有點像」
            // 的小圖示當成同類，接著誤以為下一張可以配對。
            trayVision.add(t)
        }
        val useModel = trayModel != null && trayModel.size == a.tray.size
        val tray: List<Int> = if (useModel) trayModel!! else trayVision

        // 2. 左右相鄰關係
        val pitch = a.unit * 1.18f
        val leftN = Array(n) { ArrayList<Int>() }
        val rightN = Array(n) { ArrayList<Int>() }
        for (i in 0 until n) for (j in 0 until n) {
            if (i == j || abs(tiles[i].t - tiles[j].t) > 0.35f * a.unit) continue
            val dx = (tiles[i].l - tiles[j].l).toFloat()
            if (abs(dx - pitch) < 0.3f * a.unit) leftN[i].add(j)
            if (abs(-dx - pitch) < 0.3f * a.unit) rightN[i].add(j)
        }
        val locked = BooleanArray(n) { i -> black.any { it.near(tiles[i]) } }
        // 只把確實列為某張牌 coverer 的移除算成「解鎖」，不能以矩形碰到就加分。
        val reveal = IntArray(n) { i -> tiles.indices.count { j -> i in tiles[j].coverers } }

        fun bit(i: Int) = 1L shl i
        fun isFree(i: Int, rem: Long): Boolean {
            val t = tiles[i]
            if (rem and bit(i) != 0L || locked[i] || type[i] < 0) return false
            if (t.covered) {
                // 壓在上面的牌都要能偵測到、而且都被拿掉
                if (t.coverers.isEmpty() || t.coverers.any { it >= n || rem and bit(it) == 0L }) return false
            }
            if (!t.sideLocked) return true
            val lOpen = leftN[i].isNotEmpty() && leftN[i].all { rem and bit(it) != 0L }
            val rOpen = rightN[i].isNotEmpty() && rightN[i].all { rem and bit(it) != 0L }
            return lOpen || rOpen
        }

        /** 只判斷遊戲規則是否允許點；供圖庫尚未學到新牌時安全地蒐集樣本。 */
        fun physicallyFree(i: Int): Boolean {
            val t = tiles[i]
            if (locked[i] || t.covered) return false
            return !t.sideLocked
        }

        fun eval(tr: List<Int>, pairs: Int, rev: Int): Float {
            // 消掉一對的價值要遠大於「可能解鎖一張牌」。否則 DFS 容易為了
            // 短期解鎖去累積沒有後續的單牌。
            var v = pairs * 28f - tr.size * 8f + rev * 1.5f
            if (tr.size >= SLOTS - 1) v -= 16f
            return v
        }

        var nodes = 0
        fun dfs(rem: Long, tr: List<Int>, depth: Int, pairs: Int, rev: Int): Float {
            nodes++
            var best = eval(tr, pairs, rev)
            if (depth == 0 || nodes > NODE_CAP) return best
            for (i in 0 until n) {
                if (!isFree(i, rem)) continue
                val idx = tr.indexOf(type[i])
                val v = if (idx >= 0) {
                    val nt2 = tr.toMutableList().also { it.removeAt(idx) }
                    dfs(rem or bit(i), nt2, depth - 1, pairs + 1, rev + reveal[i])
                } else {
                    if (tr.size >= SLOTS - 1) continue          // 會塞滿托盤 → 輸
                    dfs(rem or bit(i), tr + type[i], depth - 1, pairs, rev + reveal[i])
                }
                if (v > best) best = v
            }
            return best
        }

        // 3. 第一步只能是現在就能點的牌（被壓住的牌 rem=0 時不會是 free）
        var bestI = -1
        var bestV = -Float.MAX_VALUE
        var bestMatch = false
        val cands = ArrayList<Triple<Int, Float, Boolean>>()
        // 盤面上現在就能拿的同類牌是零風險配對：第一張進托盤後，第二張可立刻
        // 消除。舊 DFS 會把它和未知單牌評成接近分數，導致托盤累積無關的三種類。
        val freeSame = IntArray(n)
        val knownCount = HashMap<Int, Int>()
        for (i in 0 until n) if (type[i] >= 0) knownCount[type[i]] = (knownCount[type[i]] ?: 0) + 1
        for (i in 0 until n) if (type[i] >= 0 && isFree(i, 0L)) {
            for (j in 0 until n) if (i != j && type[j] == type[i] && isFree(j, 0L)) freeSame[i]++
        }
        for (i in 0 until n) {
            if (!isFree(i, 0L)) continue
            val idx = tray.indexOf(type[i])
            val v: Float
            if (idx >= 0) {
                val nt2 = tray.toMutableList().also { it.removeAt(idx) }
                v = dfs(bit(i), nt2, DEPTH - 1, 1, reveal[i]) + 0.01f
            } else {
                if (tray.size >= SLOTS - 1) continue
                v = dfs(bit(i), tray + type[i], DEPTH - 1, 0, reveal[i])
            }
            // 先消托盤、再啟動盤面上「現在就確定可配」的一對。這些加分只會
            // 給 uniqueMatch 通過的牌，不會因為模糊辨識而硬湊配對。
            val pairBonus = when {
                idx >= 0 -> 10_000f
                tray.isEmpty() && freeSame[i] > 0 -> 1_000f
                else -> 0f
            }
            // 沒有同類線索的單牌只有在它能帶來更好的 DFS 解鎖時才會勝出。
            val orphanPenalty = if (idx < 0 && (knownCount[type[i]] ?: 0) <= 1) 6f else 0f
            val scored = v + pairBonus - orphanPenalty
            cands.add(Triple(i, scored, idx >= 0))
            if (scored > bestV) { bestV = scored; bestI = i; bestMatch = idx >= 0 }
        }

        // ---- log 用的詳細資訊 ----
        val d = StringBuilder()
        d.append("  托盤：畫面=$trayVision").append(if (trayModel != null) " 記錄=$trayModel" else "")
            .append(if (useModel) " (採用記錄)" else " (採用畫面)").append(trayLog).append('\n')
        d.append("  牌（狀態 種類 座標）：")
        for (i in 0 until n) {
            val t = tiles[i]
            val st = when { locked[i] -> "鎖"; t.covered -> "壓"; t.sideLocked -> "夾"; else -> "可" }
            val ty = when { type[i] < 0 -> "?"; guessed[i] -> "#${type[i]}猜"; else -> "#${type[i]}" }
            d.append(" $st$ty(${t.l},${t.t})")
            if (t.covered) d.append("[壓於").append(t.coverers.joinToString(",") { "${tiles.getOrNull(it)?.l},${tiles.getOrNull(it)?.t}" }).append("]")
        }
        d.append('\n')
        if (guessLog.isNotEmpty()) d.append("  部分比對（座標=種類/距離）：").append(guessLog).append('\n')
        // 每種牌：場上張數 / 可點張數
        val byType = HashMap<Int, IntArray>()
        for (i in 0 until n) if (type[i] >= 0) {
            val c = byType.getOrPut(type[i]) { IntArray(2) }
            c[0]++; if (isFree(i, 0L)) c[1]++
        }
        d.append("  種類統計（種類:看得到/可點）：").append(byType.entries.sortedBy { it.key }.joinToString(" ") { "#${it.key}:${it.value[0]}/${it.value[1]}" }).append('\n')
        d.append("  候選（評分）：").append(cands.sortedByDescending { it.second }.take(5).joinToString(" ") {
            "(${tiles[it.first].l},${tiles[it.first].t})#${type[it.first]}${if (it.third) "配" else "放"}=%.1f".format(it.second)
        }).append(" 搜尋節點=$nodes 圖庫=${lib.size}")

        if (bestI < 0) {
            // 新關卡第一、二張牌仍在等圖庫的兩幀確認時，舊版會把它們全排除，
            // 即使托盤是空的也宣告無解。托盤空時任取一張可點的新牌不可能塞滿，
            // 可安全地讓下一幀取得第二個樣本並建立種類；托盤有牌時不冒險猜。
            if (tray.isEmpty()) {
                val probe = (0 until n).firstOrNull { type[it] < 0 && physicallyFree(it) }
                if (probe != null) {
                    d.append("\n  圖庫學習：托盤為空，安全取樣可點未知牌")
                    return Plan(tiles[probe], -1, "圖庫學習：安全取樣未知牌", d.toString())
                }
            }
            return Plan(null, -1, "沒有不會塞滿托盤的步", d.toString())
        }
        val why = when {
            bestMatch -> "配托盤 #${type[bestI]}"
            tray.isEmpty() && freeSame[bestI] > 0 -> "盤面成對（優先）#${type[bestI]}"
            else -> "放入托盤 #${type[bestI]}"
        } + " 評分=%.1f".format(bestV)
        return Plan(tiles[bestI], type[bestI], why, d.toString())
    }
}
