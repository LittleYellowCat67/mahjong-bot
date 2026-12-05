package tw.mj.bot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v2.3 格點掃描：判斷「哪裡有牌、在第幾層」的模型法（像人一樣看盤面）。
 *
 * 人看得出每一張牌，是因為知道三件事：
 *  1. 每張牌都是**一樣大的立體方塊**（牌面＋右邊、下面的厚度），四周有一圈深色描邊；
 *  2. 牌只會放在**格點**上：半欄、半列的整數倍，每高一層往左上偏一點（v2.2 量到的立體格點）；
 *  3. **上層畫在下層上面**：被上層蓋住的部分看不到；沒被蓋住的部分一定看得到它的描邊，而且不會露出盤面底色。
 *
 * v2.2 以前「先找邊、再湊成牌」：邊線要求「下面是很亮的牌面」，所以圖片牌（杯子蛋糕牌面的上緣是深紅色）、
 * 在高疊牌陰影裡的牌常常整張找不到 → 它旁邊的牌被當成可點（log 20261205：115 次點了沒反應，例如 #1872
 * 杯子蛋糕右邊的七條），也看不到可以配的圖片牌（同一關重開 35 次）。
 *
 * v2.3 反過來「先假設、再驗證」：
 *  - 用確定找到的牌（舊偵測）量出這一幀的格點：原點、半欄、半列、每層偏移（最小平方法）。
 *  - 對每個格點、每一層都問一次「這裡有沒有一張牌？」，**從最上層往下層**：
 *    這張牌**沒被已確認的上層牌蓋住的那部分描邊**，是否真的出現在預測的位置（±[SEARCH] px）。
 *    左上角看得到（規則 A）、左緣被上層蓋住只看得到上緣右段（B）、上緣被蓋住只看得到左緣下段（C）。
 *  - 描邊不看牌面是什麼：用 RGB 最大值（V），描邊 ≤ [DARK]、往牌面內 2~3 px 至少亮 [STEP]，或在陰影裡往內
 *    6 px 內亮到 1.8 倍（紅色的杯子蛋糕 V≈190，平均亮度只有 106，舊規則看不出來）；提示的螢光綠框、IQ 緞帶也算。
 *  - 物理上不可能的不算：牌的範圍裡不能露出盤面底色；上層牌正下方、正右方的「柔」的邊（底邊、陰影）只算半個；
 *    不能蓋住一個看得到的牌角；不能懸空（上面沒牌、下一層沒牌撐著，卻蓋在低 2 層以上的牌上）；
 *    同一層的兩張牌不能重疊；一個位置只能有一張牌。
 * 結果每張牌都有格點座標（半欄, 半列, 層），壓住／夾住直接由座標決定（Vision 裡 v2.2 的格點規則）。
 * 驗證（log 20261205 的 120 張截圖）：實機點了成功的 106 張仍判成可點；點了沒反應的 5 張全部判成被夾住。
 */
object LatticeScan {
    /** 描邊的 V（RGB 最大值）上限 */
    const val DARK = 90
    /** 描邊往牌面內 2~3 px 至少要亮這麼多 */
    const val STEP = 40
    /** 預測位置附近的搜尋範圍（px）：格點擬合的誤差實測 ≤ 3 px */
    const val SEARCH = 4

    /** 這一幀的格點：牌的左上角 = (x0 + i·hc + z·ox, y0 + j·hr + z·oy) */
    class Fit(val x0: Float, val y0: Float, val hc: Float, val hr: Float, val ox: Float, val oy: Float) {
        fun lx(i: Int, z: Int) = x0 + i * hc + z * ox
        fun ty(j: Int, z: Int) = y0 + j * hr + z * oy
        override fun toString() = "x0=%.1f y0=%.1f 欄距=%.1f 列距=%.1f 層偏移=(%.1f,%.1f)".format(x0, y0, 2 * hc, 2 * hr, ox, oy)
    }

    class Result(val fit: Fit?, val added: List<Tile>, val detail: String)

    /** 除錯：印出預測位置在這些點附近的假設的評估過程（JVM 工具用） */
    @JvmStatic var debugPts: List<IntArray> = emptyList()
    private fun dbg(pl: Float, pt: Float) = debugPts.isNotEmpty() && debugPts.any { abs(it[0] - pl) <= 10 && abs(it[1] - pt) <= 10 }

    // ---- 工作陣列（Vision.analyze 只有一條執行緒；重複使用，手機上避免每輪配置數 MB）
    private var bufW = 0; private var bufH = 0
    private lateinit var vA: ByteArray          // V = max(R,G,B)
    // 描邊等級：0 沒有、1 柔（陰影裡的漸變）、2 銳利（往內 2~3 px 就亮起來）
    private lateinit var tRaw: ByteArray
    private lateinit var lRaw: ByteArray
    private lateinit var topLv: ByteArray       // 上緣（上下 1 px 容許，取最高等級）
    private lateinit var leftLv: ByteArray      // 左緣（左右 1 px 容許）
    private lateinit var topPre: ShortArray     // [y*(w+1) + x] = 第 y 列 x 以左的上緣點數
    private lateinit var leftPre: ShortArray    // [y*w + x] = 第 x 欄 y 以上的左緣點數（列優先，快取友善）

    private fun ensure(w: Int, h: Int) {
        if (w == bufW && h == bufH) return
        bufW = w; bufH = h
        vA = ByteArray(w * h); tRaw = ByteArray(w * h); lRaw = ByteArray(w * h)
        topLv = ByteArray(w * h); leftLv = ByteArray(w * h)
        topPre = ShortArray((w + 1) * h); leftPre = ShortArray(w * (h + 1))
    }

    /** 盤面底色（青綠）：b 和 g 差不多、都比 r 高。條子的綠色 b 很低、藍色花 b > g，都不算。 */
    fun boardBg(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return g - r >= 12 && b * 10 >= g * 6 && b > r && g + 5 >= b && (r + g + b) / 3 < 150
    }

    private var mapY0 = 0; private var mapY1 = 0

    /** Vision 算好的「IQ 緞帶藍」點（同一個定義），與這一幀的點數：沒有緞帶的幀跳過緞帶的判斷 */
    private var ribbonA: BooleanArray? = null
    private var ribbonN = 0

    /** 建立描邊圖（上緣、左緣）與累加表，只算 [ya, yb) 列（盤面）。 */
    private fun buildMaps(img: Img, ya: Int, yb: Int) {
        val w = img.w; val h = img.h; val px = img.px
        ensure(w, h)
        val y0 = max(1, ya); val y1 = min(h - 7, yb)
        mapY0 = y0; mapY1 = y1
        // 第 1 趟：V（RGB 最大值）＋提示的螢光綠框（很少出現；V = G > 150）
        var glowN = 0
        for (i in max(0, y0 - 1) * w until min(h, y1 + 8) * w) {
            val c = px[i]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val v = if (r > g) (if (r > b) r else b) else (if (g > b) g else b)
            vA[i] = v.toByte()
            val gl = g > 150 && g - r > 90 && g - b > 90
            val lv: Byte = if (gl) 2 else 0
            tRaw[i] = lv; lRaw[i] = lv
            if (gl) glowN++
        }
        // 第 2 趟：只看暗的點（描邊候選）
        val w2 = 2 * w; val w3 = 3 * w; val w4 = 4 * w; val w5 = 5 * w; val w6 = 6 * w
        val useRibbon = ribbonN >= 100
        for (y in y0 - 1 until y1 + 1) {
            val row = y * w
            for (x in 0 until w - 7) {
                val i = row + x
                val v = vA[i].toInt() and 255
                if (v > DARK) {
                    // IQ 緞帶蓋住上緣右半段：緞帶的藍色正下方視為上緣（這一幀有緞帶才檢查）
                    if (useRibbon && tRaw[i].toInt() == 0 && ribbonA!![i + w3] && ribbonA!![i + w5]) tRaw[i] = 2
                    continue
                }
                // 銳利：往內 2~3 px 明顯變亮（牌的描邊）。柔：陰影裡（高疊牌旁邊）整體變暗、邊也變軟，往內 2~6 px 內最亮的
                // 一點是描邊的 1.8 倍以上、而且至少亮 22（陰影是乘上一個比例，比例不變）。上層牌的陰影、底邊造成的假邊幾乎都是「柔」的。
                val d2 = vA[i + w2].toInt() and 255; val d3 = vA[i + w3].toInt() and 255
                var t = if (min(d2, d3) - v >= STEP) 2 else 0
                if (t == 0) {
                    val m = max(max(d2, d3), max(max(vA[i + w4].toInt() and 255, vA[i + w5].toInt() and 255), vA[i + w6].toInt() and 255))
                    if (m >= v * 9 / 5 && m - v >= 22) t = 1
                }
                val r2 = vA[i + 2].toInt() and 255; val r3 = vA[i + 3].toInt() and 255
                var l = if (min(r2, r3) - v >= STEP) 2 else 0
                if (l == 0) {
                    val m = max(max(r2, r3), max(max(vA[i + 4].toInt() and 255, vA[i + 5].toInt() and 255), vA[i + 6].toInt() and 255))
                    if (m >= v * 9 / 5 && m - v >= 22) l = 1
                }
                if (t == 0 && useRibbon && ribbonA!![i + w3] && ribbonA!![i + w5]) t = 2
                if (t > tRaw[i]) tRaw[i] = t.toByte()
                if (l > lRaw[i]) lRaw[i] = l.toByte()
            }
            for (x in w - 7 until w) { tRaw[row + x] = 0; lRaw[row + x] = 0 }
        }
        for (y in y0 until y1) {
            val row = y * w; val base = y * (w + 1)
            var s = 0
            topPre[base] = 0
            for (x in 0 until w) {
                val i = row + x
                val t = max(tRaw[i].toInt(), max(tRaw[i - w].toInt(), tRaw[i + w].toInt()))
                val l = max(lRaw[i].toInt(), max(if (x > 0) lRaw[i - 1].toInt() else 0, if (x < w - 1) lRaw[i + 1].toInt() else 0))
                topLv[i] = t.toByte(); leftLv[i] = l.toByte()
                if (t > 0) s++
                topPre[base + x + 1] = s.toShort()
            }
        }
        // 左緣累加：leftPre[y*w + x] = sum_{y0 <= y' < y} leftAny[y'][x]
        for (x in 0 until w) leftPre[y0 * w + x] = 0
        for (y in y0 until y1) {
            val row = y * w; val nxt = (y + 1) * w
            for (x in 0 until w) leftPre[nxt + x] = (leftPre[row + x] + (if (leftLv[row + x] > 0) 1 else 0)).toShort()
        }
    }

    // ---- 遮擋：已確認、層數比較高的牌所佔的範圍（牌面＋立體邊＋描邊），存成 [x0,y0,x1,y1] × n
    private val occ = IntArray(4 * 128)
    private var occN = 0
    private val cutS = IntArray(128); private val cutE = IntArray(128)

    /**
     * 上層牌正下方、正右方這一條（px）：上層牌的底邊（深紅）、立體邊和陰影，緊接著下層牌面時看起來就像一條描邊，
     * 會被誤認成下層「下一列、低一層」位置的上緣（剛好在底邊下 4~5 px）或「右一欄、低一層」位置的左緣。
     * 這一條裡的描邊要銳利才算一整個（見 [visibleHits]）。高疊牌的陰影實測寬到約 15 px。
     */
    private const val EDGE_MARGIN = 16

    private fun occluded(x: Int, y: Int): Boolean {
        for (k in 0 until occN) { val o = 4 * k; if (x >= occ[o] && x <= occ[o + 2] && y >= occ[o + 1] && y <= occ[o + 3]) return true }
        return false
    }
    /**
     * [a,b) 減去遮擋區間後的（可見長度, 命中數）。horizontal：沿著第 [line] 列（上緣）；否則沿著第 [line] 欄（左緣）。
     * 上層牌正下方（查上緣）、正右方（查左緣）[EDGE_MARGIN] px 內：上層牌的底邊、陰影會造成假的「邊」，
     * 這一段「柔」的描邊只算半個（實測：假牌在這裡的邊 72~100% 是柔的，真的牌 73~100% 是銳利的）。
     */
    private fun visibleHits(line: Int, a0: Int, b0: Int, horizontal: Boolean, w: Int, out: IntArray) {
        val a = if (horizontal) a0.coerceIn(0, w) else a0.coerceIn(mapY0, mapY1)
        val b = if (horizontal) b0.coerceIn(0, w) else b0.coerceIn(mapY0, mapY1)
        var vis = 0; var hits = 0; var halfOff = 0
        val lineOk = if (horizontal) line in mapY0 until mapY1 else line in 0 until w
        if (b > a && lineOk) {
            // 完全遮住的區間 [cutS, cutE)、只算銳利的區間 [zoneS, zoneE)
            var n = 0; var nz = 0
            for (k in 0 until occN) {
                val o = 4 * k
                val lo = if (horizontal) occ[o + 1] else occ[o]; val hi = if (horizontal) occ[o + 3] else occ[o + 2]
                val s0 = if (horizontal) occ[o] else occ[o + 1]; val e0 = (if (horizontal) occ[o + 2] else occ[o + 3]) + 1
                if (e0 <= a || s0 >= b) continue
                val ss = max(a, s0); val ee = min(b, e0)
                if (line in lo..hi) {
                    var p = n
                    while (p > 0 && cutS[p - 1] > ss) { cutS[p] = cutS[p - 1]; cutE[p] = cutE[p - 1]; p-- }
                    cutS[p] = ss; cutE[p] = ee; n++
                } else if (line > hi && line <= hi + EDGE_MARGIN && nz < zoneS.size) {
                    zoneS[nz] = ss; zoneE[nz] = ee; nz++
                }
            }
            var cur = a
            for (k in 0..n) {
                val segEnd = if (k < n) cutS[k] else b
                if (segEnd > cur) {
                    vis += segEnd - cur
                    hits += if (horizontal) topPre[line * (w + 1) + segEnd] - topPre[line * (w + 1) + cur]
                            else leftPre[segEnd * w + line] - leftPre[cur * w + line]
                    // 落在上層牌底邊／右邊旁的那一段：「柔」的命中只算半個（可能是陰影；實測假牌在這裡 ≤ 52%、真的牌 ≥ 80%）
                    for (q in 0 until nz) {
                        val zs = max(cur, zoneS[q]); val ze = min(segEnd, zoneE[q])
                        for (p in zs until ze) {
                            val lv = if (horizontal) topLv[line * w + p].toInt() else leftLv[p * w + line].toInt()
                            if (lv == 1 && !zoneCounted(p, q, zoneS, zoneE)) halfOff++
                        }
                    }
                }
                if (k < n) cur = max(cur, cutE[k])
            }
        }
        out[0] = vis; out[1] = hits - (halfOff + 1) / 2
    }
    private val zoneS = IntArray(64); private val zoneE = IntArray(64)
    /** 同一點落在好幾個上層牌的旁邊時只扣一次：只在第一個包含它的區間扣 */
    private fun zoneCounted(p: Int, q: Int, zs: IntArray, ze: IntArray): Boolean {
        for (r in 0 until q) if (p >= zs[r] && p < ze[r]) return true
        return false
    }

    /**
     * 沿著線上可見的部分，夾在兩段描邊中間、最長的一段「沒有描邊」（遮住的部分不算缺口；看得到的部分頭尾的空白也不算，
     * 那多半是上層牌的陰影或牌角）。錯半格、跨兩張牌的假設，中間一定有一段兩張牌之間的空隙。
     */
    private fun maxGap(line: Int, a0: Int, b0: Int, horizontal: Boolean, w: Int): Int {
        val a = if (horizontal) a0.coerceIn(0, w) else a0.coerceIn(mapY0, mapY1)
        val b = if (horizontal) b0.coerceIn(0, w) else b0.coerceIn(mapY0, mapY1)
        var gap = 0; var best = 0; var seenHit = false
        for (p in a until b) {
            val x = if (horizontal) p else line; val y = if (horizontal) line else p
            if (y < mapY0 || y >= mapY1 || x < 0 || x >= w || occluded(x, y)) { gap = 0; seenHit = false; continue }
            val lv = if (horizontal) topLv[y * w + x].toInt() else leftLv[y * w + x].toInt()
            if (lv >= 1) { if (seenHit && gap > best) best = gap; gap = 0; seenHit = true } else gap++
        }
        return best
    }

    /** 範圍內看得到的取樣點中，盤面底色的比例（看得到的點太少回傳 0）。 */
    private fun bandBg(img: Img, x0: Float, y0: Float, x1: Float, y1: Float, step: Int = 3): Float {
        var b = 0; var n = 0
        var y = y0.toInt()
        while (y < y1 && y < img.h) {
            var x = x0.toInt()
            while (x < x1 && x < img.w) {
                if (x >= 0 && y >= 0 && !occluded(x, y)) { n++; if (boardBg(img.px[y * img.w + x])) b++ }
                x += step
            }
            y += step
        }
        return if (n < 6) 0f else b.toFloat() / n
    }

    private class Cand(val i: Int, val j: Int, val z: Int, val l: Int, val t: Int, val rule: Char, val score: Int, val note: String)
    private class Acc(val i: Int, val j: Int, val z: Int, val l: Int, val t: Int)

    /**
     * [seeds]：舊偵測找到的牌（已由 [lat] 算好格點座標 gi/gj/gz/gc）。回傳新找到的牌（格點座標已填），不改動 seeds。
     * [ya], [yb]：盤面範圍（牌的上緣可能出現的列）；[wf], [hf]：Tile 的 r、b 用的大小（和舊偵測一致）。
     */
    fun scan(img: Img, seeds: List<Tile>, lat: Lattice, wf: Int, hf: Int, ya: Int, yb: Int, ribbon: BooleanArray? = null, ribbonCount: Int = 0): Result {
        val w = img.w; val h = img.h
        ribbonA = ribbon; ribbonN = if (ribbon != null && ribbon.size == w * h) ribbonCount else 0
        val comp = seeds.filter { it.gc >= 0 }.groupBy { it.gc }.maxByOrNull { it.value.size }?.value
            ?: return Result(null, emptyList(), "沒有格點")
        if (comp.size < 3) return Result(null, emptyList(), "格點上的牌不到 3 張")
        val fit = fitLattice(comp, lat)
        val C = 2 * fit.hc; val R = 2 * fit.hr
        val tm0 = System.nanoTime()
        // 只算盤面所在的範圍：種子上下各 2.5 列（假設的牌最多在種子外 5 個半列，左緣再往下 0.9 列）
        val tMin = comp.minOf { it.t }; val tMax = comp.maxOf { it.t }
        val mapA = max(ya - SEARCH - 4, (tMin - 2.6f * R).toInt())
        val mapB = min(min(h - 8, (yb + 1.1f * R).toInt()), (tMax + 3.6f * R).toInt())
        buildMaps(img, mapA, mapB)
        lastMapsNs = System.nanoTime() - tm0

        val sw = (1.05f * C).roundToInt(); val sh = (1.06f * R).roundToInt()
        val zmin = comp.minOf { it.gz }; val zmax = comp.maxOf { it.gz }
        val imin = comp.minOf { it.gi } - 4; val imax = comp.maxOf { it.gi } + 4
        val jmin = comp.minOf { it.gj } - 5; val jmax = comp.maxOf { it.gj } + 5

        val acc = ArrayList<Acc>()
        for (s in comp) acc.add(Acc(s.gi, s.gj, s.gz, s.l, s.t))
        val others = seeds.filter { it !in comp }      // 不在主群的偵測：只用來避免重複
        val added = ArrayList<Tile>()
        val notes = StringBuilder()
        val tmp = IntArray(2)
        val dupD = (0.10f * C).roundToInt()
        fun duplicate(l: Int, t: Int) = acc.any { abs(it.l - l) <= dupD && abs(it.t - t) <= dupD } ||
            others.any { abs(it.l - l) <= dupD && abs(it.t - t) <= dupD }
        fun conflict(i: Int, j: Int, z: Int) = acc.any { it.z == z && abs(it.i - i) < 2 && abs(it.j - j) < 2 }

        // 線段的相對位置
        val tx0 = (0.10f * C).toInt(); val tx1 = (0.90f * C).toInt()
        val ly0 = (0.10f * R).toInt(); val ly1 = (0.88f * R).toInt()
        val S = SEARCH

        for (z in zmax + 1 downTo zmin - 1) {
            val higher = acc.filter { it.z > z }
            val cands = ArrayList<Cand>()
            for (i in imin..imax) for (j in jmin..jmax) {
                val pl = fit.lx(i, z); val pt = fit.ty(j, z)
                if (pl < -8 || pl + 0.95f * C > w + 4 || pt < ya - 4 || pt > yb || pt + R > h - 120) continue
                if (conflict(i, j, z)) continue
                val pli = pl.roundToInt(); val pti = pt.roundToInt()
                val dg = dbg(pl, pt)
                // ---- 快速篩選（不管遮擋）：預測位置附近的上緣、左緣點數
                var rawT = 0; var rawL = 0
                for (dy in -S..S) {
                    val y = pti + dy
                    if (y < mapY0 || y >= mapY1) continue
                    val a = (pli + tx0 + S).coerceIn(0, w); val b = (pli + tx1 - S).coerceIn(0, w)
                    if (b > a) rawT = max(rawT, topPre[y * (w + 1) + b] - topPre[y * (w + 1) + a])
                }
                for (dx in -S..S) {
                    val x = pli + dx
                    if (x < 0 || x >= w) continue
                    val a = (pti + ly0 + S).coerceIn(mapY0, mapY1); val b = (pti + ly1 - S).coerceIn(mapY0, mapY1)
                    if (b > a) rawL = max(rawL, leftPre[b * w + x] - leftPre[a * w + x])
                }
                if (dg) Trace.log("DBG hyp ($i,$j,$z) pred (%.1f,%.1f) raw top=$rawT left=$rawL".format(pl, pt))
                if (rawT + rawL < 12) continue
                // ---- 看得到的牌角不可能被蓋住：比 z 低的種子，它左上角的上緣、左緣（舊偵測就是靠這兩段找到它的）
                // 若落在這個假設的範圍裡，這個假設就不可能存在（例：182846 #134 高 5 層的假牌會蓋住看得到的六筒）。
                var hidesSeed = false
                for (sd in comp) {
                    if (sd.gz >= z) continue
                    val x0 = pli + 3; val y0 = pti + 3; val x1 = pli + sw - 3; val y1 = pti + sh - 3
                    val topSeg = sd.t in y0..y1 && sd.l + 0.35f * C >= x0 && sd.l + 4 <= x1
                    val leftSeg = sd.l in x0..x1 && sd.t + 0.35f * R >= y0 && sd.t + 4 <= y1
                    if (topSeg || leftSeg) { hidesSeed = true; break }
                }
                if (hidesSeed) { if (dg) Trace.log("DBG   would hide a visible seed corner"); continue }
                // ---- 遮擋：比 z 高、而且和這個位置重疊的已確認牌（被它們蓋住的描邊不看）。它們正下方、正右方 [EDGE_MARGIN] px
                // 內的描邊，柔的只算半個：上層牌的底邊、陰影緊接著下層牌面，看起來就像一條描邊（182846 #134、190327 #5、
                // 20261205 #1949、#1956 的假牌：這裡的邊 72~100% 是柔的；真的牌 73~100% 是銳利的）。
                occN = 0
                val bx0 = pli - S - 4 - EDGE_MARGIN; val by0 = pti - S - 4 - EDGE_MARGIN; val bx1 = pli + sw + S + 4; val by1 = pti + sh + S + 4
                for (o in higher) {
                    val ox0 = o.l - 2; val oy0 = o.t - 2; val ox1 = o.l + sw + 2; val oy1 = o.t + sh + 2
                    if (ox1 < bx0 || ox0 > bx1 || oy1 < by0 || oy0 > by1 || occN >= 127) continue
                    occ[4 * occN] = ox0; occ[4 * occN + 1] = oy0; occ[4 * occN + 2] = ox1; occ[4 * occN + 3] = oy1; occN++
                }
                // ---- 局部搜尋（分開找）：先找上緣所在的列，再找左緣所在的欄，最後在附近微調
                var bt = pti; var bestT = -1
                for (dy in -S..S) {
                    visibleHits(pti + dy, pli + tx0, pli + tx1, true, w, tmp)
                    if (tmp[1] > bestT || (tmp[1] == bestT && abs(dy) < abs(bt - pti))) { bestT = tmp[1]; bt = pti + dy }
                }
                var bl = pli; var bestL = -1
                for (dx in -S..S) {
                    visibleHits(pli + dx, bt + ly0, bt + ly1, false, w, tmp)
                    if (tmp[1] > bestL || (tmp[1] == bestL && abs(dx) < abs(bl - pli))) { bestL = tmp[1]; bl = pli + dx }
                }
                var best = -1; var fl = bl; var ft = bt
                for (dy in -1..1) for (dx in -1..1) {
                    val l = bl + dx; val t = bt + dy
                    if (abs(l - pli) > S || abs(t - pti) > S) continue
                    visibleHits(t, l + tx0, l + tx1, true, w, tmp); val th = tmp[1]
                    visibleHits(l, t + ly0, t + ly1, false, w, tmp); val lh = tmp[1]
                    if (th + lh > best) { best = th + lh; fl = l; ft = t }
                }
                bl = fl; bt = ft
                if (dg) Trace.log("DBG   best=$best at ($bl,$bt) occ=$occN " + (0 until occN).joinToString { "[${occ[4 * it]},${occ[4 * it + 1]},${occ[4 * it + 2]},${occ[4 * it + 3]}]" })
                if (best < 12) continue
                if (duplicate(bl, bt)) { if (dg) Trace.log("DBG   duplicate"); continue }
                // 別名：高 6 層、往右下一格的位置在畫面上只差約 (5, 4) px —— 用擬合誤差決定是哪一個
                val errHere = abs(bl - pl) + abs(bt - pt)
                var aliasBetter = false
                for (s in intArrayOf(-1, 1)) {
                    val az = z + 6 * s
                    if (az < zmin - 1 || az > zmax + 1) continue
                    if (abs(bl - fit.lx(i + s, az)) + abs(bt - fit.ty(j + s, az)) + 1.5f < errHere) aliasBetter = true
                }
                if (aliasBetter) { if (dg) Trace.log("DBG   alias"); continue }

                visibleHits(bt, bl + tx0, bl + tx1, true, w, tmp); val tv = tmp[0]; val th = tmp[1]
                visibleHits(bl, bt + ly0, bt + ly1, false, w, tmp); val lv = tmp[0]; val lh = tmp[1]
                // 牌的範圍裡不會露出盤面底色：整個牌面大多是底色 → 不是牌；牌面最下面一條、最右邊一條是空白米色或圖片的邊
                // （花牌的葉子最多佔 11%），被上層牌蓋住的部分不算。假設的牌若是「上層牌的底邊＋下層牌的左緣」湊出來的，
                // 下半截會是盤面底色（log 20261205 #1949 右下角）。
                val bAll = bandBg(img, bl + 0.12f * C, bt + 0.18f * R, bl + 0.88f * C, bt + 0.90f * R, 6)
                val bBot = bandBg(img, bl + 0.12f * C, bt + 0.85f * R, bl + 0.88f * C, bt + 0.95f * R)
                val bRight = bandBg(img, bl + 0.80f * C, bt + 0.12f * R, bl + 0.92f * C, bt + 0.88f * R)
                val bLow = bandBg(img, bl + 0.12f * C, bt + 0.50f * R, bl + 0.88f * C, bt + 0.95f * R)
                if (bAll > 0.5f || bBot > 0.35f || bRight > 0.35f || bLow > 0.45f) {
                    if (dg) Trace.log("DBG   bg all=%.2f bot=%.2f right=%.2f low=%.2f".format(bAll, bBot, bRight, bLow)); continue
                }
                val gT = if (tv > 0) maxGap(bt, bl + tx0, bl + tx1, true, w) else 0
                val gL = if (lv > 0) maxGap(bl, bt + ly0, bt + ly1, false, w) else 0
                // 右上角之後（下一張牌開始前）上緣要斷開：排除「跨兩張牌、錯半欄」的假設
                visibleHits(bt, bl + (0.955f * C).toInt(), bl + (1.02f * C).toInt(), true, w, tmp); val endV = tmp[0]; val endH = tmp[1]
                val endOk = endV < 3 || endH * 10 <= endV * 4
                val rule: Char = when {
                    // A：左上角（上緣＋左緣，看得到的部分）都對
                    tv >= 0.18f * C && th >= 0.70f * tv && lv >= 0.15f * R && lh >= 0.60f * lv &&
                        gT <= 0.08f * C && gL <= 0.12f * R -> 'A'
                    // B：左緣被上層牌蓋住，只看得到上緣的右段：要更長、缺口更小，而且右端要斷在牌角
                    lv < 0.15f * R && tv >= 0.35f * C && th >= 0.72f * tv && gT <= 0.06f * C && endOk -> 'B'
                    // C：上緣被蓋住，只看得到左緣的下段（左下角下面常緊接著別張牌的圖案，所以不檢查下端，改要求不能有缺口）
                    tv < 0.18f * C && lv >= 0.35f * R && lh >= 0.80f * lv && gL <= 0.05f * R -> 'C'
                    else -> ' '
                }
                if (dg) Trace.log("DBG   tv=$tv th=$th lv=$lv lh=$lh gT=$gT gL=$gL end=$endH/$endV rule=$rule")
                if (rule == ' ') continue
                cands.add(Cand(i, j, z, bl, bt, rule, th + lh, "上緣 $th/$tv 左緣 $lh/$lv"))
            }
            // 同一層：A 先、命中多的先；重疊的只留一張
            for (c in cands.sortedWith(compareBy<Cand>({ it.rule }, { -it.score }))) {
                if (conflict(c.i, c.j, c.z) || duplicate(c.l, c.t)) continue
                acc.add(Acc(c.i, c.j, c.z, c.l, c.t))
                val t = Tile(c.l, c.t, c.l + wf, c.t + hf)
                t.gi = c.i; t.gj = c.j; t.gz = c.z; t.gc = comp[0].gc; t.inferred = true
                added.add(t)
                if (notes.isNotEmpty()) notes.append("；")
                notes.append("(${c.l},${c.t}) 層${c.z - zmin} ${c.rule} ${c.note}")
            }
        }
        // ---- 懸空的牌：上面沒有牌、正下方一層也沒有任何牌撐著，卻蓋在低 2 層以上、看得到的牌上 —— 不可能，
        // 那是牌面圖案（白板的黑框內框，偏移剛好接近「右下半格、高 4 層」的格點，174644 #407、20261205 #1972）。
        val floating = added.filter { t ->
            val above = acc.any { it.z > t.gz && abs(it.i - t.gi) <= 1 && abs(it.j - t.gj) <= 1 }
            val support = acc.any { it.z == t.gz - 1 && abs(it.i - t.gi) <= 1 && abs(it.j - t.gj) <= 1 }
            val deep = acc.any { it.z <= t.gz - 2 && abs(it.i - t.gi) <= 1 && abs(it.j - t.gj) <= 1 }
            !above && !support && deep
        }
        if (floating.isNotEmpty()) {
            added.removeAll(floating.toSet())
            notes.append("；懸空不算：" + floating.joinToString(" ") { "(${it.l},${it.t})" })
        }
        lastScanNs = System.nanoTime() - tm0
        return Result(fit, added, notes.toString())
    }

    /** 計時（JVM 效能測試用） */
    @JvmStatic var lastMapsNs = 0L
    @JvmStatic var lastScanNs = 0L

    /** 最小平方法：l = x0 + i·hc + z·ox、t = y0 + j·hr + z·oy。層數或欄列太少時沿用 [lat] 的比例。 */
    fun fitLattice(comp: List<Tile>, lat: Lattice): Fit {
        fun solve3(rows: List<DoubleArray>, rhs: List<Double>): DoubleArray? {
            val m = Array(3) { DoubleArray(4) }
            for ((k, r) in rows.withIndex()) for (p in 0 until 3) { m[p][3] += r[p] * rhs[k]; for (q in 0 until 3) m[p][q] += r[p] * r[q] }
            for (c in 0 until 3) {
                var piv = c; for (r in c + 1 until 3) if (abs(m[r][c]) > abs(m[piv][c])) piv = r
                if (abs(m[piv][c]) < 1e-6) return null
                val t = m[c]; m[c] = m[piv]; m[piv] = t
                for (r in 0 until 3) if (r != c) { val f = m[r][c] / m[c][c]; for (q in c until 4) m[r][q] -= f * m[c][q] }
            }
            return DoubleArray(3) { m[it][3] / m[it][it] }
        }
        val zs = comp.map { it.gz }.toSet(); val iz = comp.map { it.gi }.toSet(); val jz = comp.map { it.gj }.toSet()
        var hc = lat.hc; var hr = lat.hr; var ox = lat.ox; var oy = lat.oy
        if (comp.size >= 5 && zs.size >= 2 && iz.size >= 3) {
            val s = solve3(comp.map { doubleArrayOf(1.0, it.gi.toDouble(), it.gz.toDouble()) }, comp.map { it.l.toDouble() })
            if (s != null && abs(s[1] - lat.hc) <= 0.04 * lat.hc && s[2] in -0.30 * lat.hc..-0.08 * lat.hc) { hc = s[1].toFloat(); ox = s[2].toFloat() }
        }
        if (comp.size >= 5 && zs.size >= 2 && jz.size >= 3) {
            val s = solve3(comp.map { doubleArrayOf(1.0, it.gj.toDouble(), it.gz.toDouble()) }, comp.map { it.t.toDouble() })
            if (s != null && abs(s[1] - lat.hr) <= 0.04 * lat.hr && s[2] in -0.30 * lat.hr..-0.08 * lat.hr) { hr = s[1].toFloat(); oy = s[2].toFloat() }
        }
        val x0 = comp.map { it.l - it.gi * hc - it.gz * ox }.sorted().let { it[it.size / 2] }
        val y0 = comp.map { it.t - it.gj * hr - it.gz * oy }.sorted().let { it[it.size / 2] }
        return Fit(x0, y0, hc, hr, ox, oy)
    }
}
