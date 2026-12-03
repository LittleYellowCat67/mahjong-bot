package tw.mj.bot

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
class Plan(val tile: Tile?, val why: String)

object Planner {
    private const val SLOTS = 4
    private const val DEPTH = 6
    private const val NODE_CAP = 250_000
    private const val GUESS_MAX = 27f     // 部分比對：實測同種 21~25，不同種 34 以上
    private const val GUESS_MARGIN = 6f

    private class LibEntry(val type: Int, val sym: Feat, val face: IntArray)
    private val lib = ArrayList<LibEntry>()

    val libSize: Int get() = lib.size

    private fun overlap(a: Tile, b: Tile) = a.l < b.r && b.l < a.r && a.t < b.b && b.t < a.b

    /** 完整的牌 → 圖庫種類（沒見過就新增）。 */
    private fun libType(t: Tile): Int {
        val f = t.feat ?: return -1
        var best = -1; var bd = Float.MAX_VALUE
        for (e in lib) { val d = Vision.dist(e.sym, f); if (d < bd) { bd = d; best = e.type } }
        if (bd < Vision.MATCH) return best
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

    fun plan(a: Analysis, black: List<Tile>): Plan {
        val tiles = a.tiles.take(63)
        val n = tiles.size

        // 1. 種類：完整的牌查圖庫；被壓住的牌用部分比對猜
        val type = IntArray(n) { -1 }
        val guessed = BooleanArray(n)
        for (i in 0 until n) if (!tiles[i].covered) type[i] = libType(tiles[i])
        val guessLog = StringBuilder()
        for (i in 0 until n) if (tiles[i].covered) {
            val (g, d) = guess(tiles[i])
            if (g >= 0) { type[i] = g; guessed[i] = true; guessLog.append(" (${tiles[i].l},${tiles[i].t})=#$g/%.0f".format(d)) }
        }

        val tray = ArrayList<Int>()
        for ((k, s) in a.tray.withIndex()) {
            var t = -1; var bd = Float.MAX_VALUE
            for (e in lib) { val d = Vision.dist(e.sym, s.feat); if (d < bd) { bd = d; t = e.type } }
            if (bd >= Vision.MATCH) {
                // 圖庫沒有：和托盤前面的牌比，一樣就同種
                val prev = (0 until k).firstOrNull { Vision.dist(a.tray[it].feat, s.feat) < Vision.MATCH }
                t = if (prev != null) tray[prev] else 1000 + k
            }
            tray.add(t)
        }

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
        val reveal = IntArray(n) { i -> tiles.count { o -> o !== tiles[i] && o.covered && overlap(tiles[i], o) } }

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

        fun eval(tr: List<Int>, pairs: Int, rev: Int): Float {
            var v = pairs * 10f - tr.size * 3f + rev * 0.5f
            if (tr.size >= SLOTS - 1) v -= 6f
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
            if (v > bestV) { bestV = v; bestI = i; bestMatch = idx >= 0 }
        }

        val info = " 圖庫=${lib.size} 托盤種類=$tray 猜=${guessed.count { it }}$guessLog"
        if (bestI < 0) return Plan(null, "沒有不會塞滿托盤的步$info")
        val why = (if (bestMatch) "配托盤" else "放入托盤") + " #${type[bestI]} 評分=%.1f 搜尋=%d".format(bestV, nodes) + info
        return Plan(tiles[bestI], why)
    }
}
