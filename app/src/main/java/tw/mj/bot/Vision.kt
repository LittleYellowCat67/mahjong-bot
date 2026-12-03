package tw.mj.bot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 一張偵測到的牌。所有座標都是「縮放到寬 720」後的座標。
 *
 * v2.0：Vision 不再依賴 android.graphics（輸入改為 [Img]），整個辨識流程可以在 JVM 上用實機截圖重播測試。
 */
class Tile(
    val l: Int, val t: Int, val r: Int, val b: Int,
    val leftN: Boolean, val rightN: Boolean
) {
    /** 被壓住（上層有牌疊在它的牌面上）。 */
    var covered = false
    /** 壓在這張牌上、而且本身也偵測得到的牌（索引）。全部拿掉後這張牌才會變成可點。 */
    val coverers = ArrayList<Int>()
    /** 有壓住的跡象，但壓在上面的牌沒有被偵測到：無法模擬它何時解鎖。 */
    var coverUnknown = false
    /** 標準化後的牌面（[Face.W]×[Face.H]）；被壓住的牌只有看得到的格子有效（見 Face.vis）。 */
    var face: Face? = null

    val cx: Int get() = (l + r) / 2
    val cy: Int get() = (t + b) / 2
    val sideLocked: Boolean get() = leftN && rightN
    val free: Boolean get() = !covered && !sideLocked
    fun near(o: Tile) = abs(l - o.l) < 10 && abs(t - o.t) < 10
    override fun toString() = "($l,$t)"
}

class TraySlot(val index: Int, val face: Face)

class Analysis(val w: Int, val h: Int, val unit: Float, val tiles: List<Tile>, val tray: List<TraySlot>) {
    /** Vita 的 Out of space 彈窗內有 4 張縮小的托盤示意牌（unit≈77，正常盤面 101~108）。 */
    val looksLikeOutOfSpace: Boolean get() = tiles.size in 3..5 && unit < 90f
}

object Vision {
    const val W = 720

    // 牌面座標相對於「上緣左端 (l,t)」與牌寬 unit 的固定比例：由實機 log 中 6,500 張完整牌面量測
    // （VisionCalib 測試會重新量測並比對）。被壓住的牌看不到完整的米白色範圍，只能用幾何方式定位牌面。
    const val FACE_X0 = 0.038f
    const val FACE_Y0 = 0.028f
    const val FACE_W = 1.140f
    const val FACE_H = 1.371f
    /** 同一層左右相鄰兩張牌的上緣左端距離（以 unit 計，實機量測 1.22~1.24） */
    const val PITCH = 1.23f

    private fun lum(c: Int) = (((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)) / 3
    private fun sat(c: Int): Int {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return max(r, max(g, b)) - min(r, min(g, b))
    }

    /** 遊戲「提示」時可配對的牌外圍有螢光綠框（例如 27,246,32）；它取代了原本的邊線／陰影。 */
    private fun glow(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return g > 150 && g - r > 90 && g - b > 90
    }

    private fun tileLike(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        return (mn > 120 && mx - mn < 40) || (r > 85 && r - g > 45)
    }

    private class Run(val y: Int, val x0: Int, val x1: Int)

    // 重複使用的工作陣列：Bot 只有一條分析執行緒，避免每輪配置 3~4 個 1.1M 元素的陣列（GC 壓力）。
    private var bufN = 0
    private lateinit var dark: BooleanArray
    private lateinit var bright: BooleanArray
    private lateinit var lumA: IntArray
    private lateinit var tm: BooleanArray
    private lateinit var lm: BooleanArray

    private fun ensure(n: Int) {
        if (n == bufN) { tm.fill(false); lm.fill(false); return }
        bufN = n
        dark = BooleanArray(n); bright = BooleanArray(n); lumA = IntArray(n)
        tm = BooleanArray(n); lm = BooleanArray(n)
    }

    /**
     * 偵測方式：每張牌面的「上緣」與「左緣」都有一條邊線，邊線內側是很亮的牌面。
     * 下面一排的牌會蓋住上一排的側邊，所以不能用下緣判斷。
     *
     * v2.0 修正：疊在別張牌「牌面上」的上層牌，邊線不是深色描邊，而是一道灰色陰影（亮度 115~195，
     * 舊版要求 max<115 而完全看不到）。這類牌通常正是可點的上層牌；漏掉它們會讓下面那張被壓住的牌
     * 被當成可點，牌面圖案也混入兩張牌，造成圖庫多出假種類。現在接受「無彩度、且比下方/右方牌面
     * 暗 70 以上」的陰影邊；遊戲提示時的螢光綠外框也視為邊線。
     */
    @Synchronized
    fun analyze(img: Img): Analysis {
        val w = img.w; val h = img.h
        val px = img.px
        ensure(w * h)
        for (i in 0 until w * h) {
            val c = px[i]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            dark[i] = mx < 115 && g <= r + 15 && r < 100   // 排除深綠色的條子
            bright[i] = mn > 222
            lumA[i] = (r + g + b) / 3
        }

        val y0 = 270
        val y1 = min(h - 180, h - 8)
        for (y in y0 until y1) {
            for (x in 0 until w - 6) {
                val i = y * w + x
                if (bright[i + 3 * w] && bright[i + 5 * w] &&
                    (dark[i] || glow(px[i]) || (lumA[i] < 175 && sat(px[i]) < 40 && lumA[i + 4 * w] - lumA[i] > 70))) tm[i] = true
                if (bright[i + 3] && bright[i + 5] &&
                    (dark[i] || glow(px[i]) || (lumA[i] < 175 && sat(px[i]) < 40 && lumA[i + 4] - lumA[i] > 70))) lm[i] = true
            }
        }

        val runs = ArrayList<Run>()
        for (y in y0 until y1) {
            var x = 0
            while (x < w) {
                if (tm[y * w + x]) {
                    val s = x
                    while (x < w && tm[y * w + x]) x++
                    if (x - s >= 12) runs.add(Run(y, s, x))
                } else x++
            }
        }

        val longs = runs.map { it.x1 - it.x0 }.filter { it >= 60 }.sorted()
        val unit = if (longs.isEmpty()) 110f else longs[longs.size / 2].toFloat()
        val wf = (unit * 1.18f).toInt()
        val hf = (unit * 1.40f).toInt()

        val cands = ArrayList<Run>()
        for (rn in runs) {
            val len = rn.x1 - rn.x0
            if (len < 0.8f * unit || len > 1.15f * unit) continue
            if (cands.any { abs(it.y - rn.y) < 6 && abs(it.x0 - rn.x0) < 10 }) continue
            cands.add(rn)
        }

        class Raw(val l: Int, val t: Int, val r: Int, val b: Int, val legacyCov: Boolean, val ln: Boolean, val rn: Boolean)
        val raws = ArrayList<Raw>()
        for (c in cands) {
            // 找左緣框線所在的那一欄
            val ya = c.y + (0.11f * unit).toInt()
            val yb = min(h - 1, c.y + (0.5f * unit).toInt())   // 只看上半段：被壓住的牌左緣下半會被蓋掉
            var best = 0f; var bx = -1
            for (x in max(0, c.x0 - (0.15f * unit).toInt()) until c.x0 - 2) {
                if (x + 2 >= w) break
                var n = 0
                for (y in ya until yb) { val i = y * w + x; if (lm[i] || lm[i + 1] || lm[i + 2]) n++ }
                val f = n.toFloat() / max(1, yb - ya)
                if (f > best) { best = f; bx = x }
            }
            if (best < 0.5f || bx < 0) continue

            val left = bx; val top = c.y
            val right = left + wf; val bot = top + hf
            if (right >= w || bot >= h) continue
            if (raws.any { abs(it.l - left) < 10 && abs(it.t - top) < 10 }) continue

            // 舊版的「從牌外伸入的上緣 / 左上角」判斷保留為後備：壓在上面的牌偵測不到時仍能知道它被壓住。
            val ix0 = left + 8; val ix1 = right - 4
            val iy0 = top + 8; val iy1 = bot - 8
            var cov = false
            for (o in runs) {
                if (o.y < iy0 || o.y > iy1) continue
                val overlapW = min(o.x1, ix1) - max(o.x0, ix0)
                if (overlapW < 0.25f * unit) continue
                if (o.x0 < left - 0.12f * unit && overlapW >= 0.55f * unit) { cov = true; break }
                val qa = o.y + 5; val qb = min(h - 1, o.y + (0.4f * unit).toInt())
                var bestC = 0f
                for (x in max(0, o.x0 - 16) until o.x0 - 1) {
                    if (x + 2 >= w) break
                    var n = 0
                    for (q in qa until qb) { val i = q * w + x; if (lm[i] || lm[i + 1] || lm[i + 2]) n++ }
                    bestC = max(bestC, n.toFloat() / max(1, qb - qa))
                }
                if (bestC >= 0.5f) { cov = true; break }
            }
            if (!cov) {
                // 從上方伸進來的牌：左緣線在牌面內，而且從牌面頂端就開始
                val head = (0.15f * unit).toInt()
                loop@ for (x in ix0 until ix1) {
                    var n = 0; var nh = 0
                    for (y in iy0 until iy1) if (lm[y * w + x]) { n++; if (y - iy0 < head) nh++ }
                    if (nh > 0.5f * head && n >= 0.5f * unit) { cov = true; break@loop }
                }
            }

            fun frac(xa0: Int, xb0: Int): Float {
                val xa = max(0, xa0); val xb = min(w, xb0)
                if (xb - xa < 3) return 0f
                var tot = 0; var hit = 0
                var y = top + (0.4f * unit).toInt()
                while (y < bot - (0.4f * unit).toInt()) {
                    var x = xa
                    while (x < xb) {
                        tot++; if (tileLike(px[y * w + x])) hit++
                        x += 3
                    }
                    y += 6
                }
                return if (tot == 0) 0f else hit.toFloat() / tot
            }
            val ln = frac(left - (0.3f * unit).toInt(), left - 3) > 0.6f
            val rnb = frac(right + (0.05f * unit).toInt(), right + (0.35f * unit).toInt()) > 0.6f
            raws.add(Raw(left, top, right, bot, cov, ln, rnb))
        }

        // ---- 左右被夾（v2.0）：像素取樣只知道「旁邊有牌面顏色」，但那常常是「下層」的牌（上層牌疊在半格錯開的
        // 下層牌上）。下層的牌不會擋住左右。實機點擊結果顯示舊判斷讓約 4% 實際可點的牌被當成被夾住。
        // 現在要求：同一層的鄰位（同一列、相距 PITCH）上確實有偵測到的牌，或該鄰位左上角被更上層的牌擋住（看不到
        // 但可能有牌）；鄰位若在螢幕外，或明明看得到卻沒有牌，就不算被夾。
        fun slotBlocked(a: Raw, dir: Int): Boolean {
            val sl = a.l + dir * PITCH * unit
            if (sl + 0.5f * wf < 0 || sl + 0.5f * wf > w) return false
            if (raws.any { it !== a && abs(it.t - a.t) <= 0.15f * unit && abs(it.l - sl) <= 0.2f * unit }) return true
            val cx = sl + 0.12f * unit; val cy = a.t + 0.12f * unit
            return raws.any { it !== a && it.l < cx && cx < it.r && it.t < cy && cy < it.b }
        }
        val tiles = raws.map { Tile(it.l, it.t, it.r, it.b, it.ln && slotBlocked(it, -1), it.rn && slotBlocked(it, +1)) }

        // ---- 覆蓋關係（v2.0）：一張牌只有「上緣與左上角都看得到」才會被偵測到，所以若 B 的上緣落在 A 的牌面
        // 內部，B 一定畫在 A 的上面 → B 壓住 A。這是由偵測到的幾何直接推得，不靠邊線長度門檻（舊版差 1 px
        // 就漏判，實機 log 中約 9% 的「可點」牌其實被壓住）。
        for ((i, a) in tiles.withIndex()) {
            for ((j, o) in tiles.withIndex()) {
                if (i == j) continue
                if (o.t <= a.t + 0.08f * unit || o.t >= a.b - 0.12f * unit) continue
                val ov = min(o.r, a.r - 4) - max(o.l, a.l + 8)
                if (ov >= 0.25f * unit) a.coverers.add(j)
            }
            a.covered = a.coverers.isNotEmpty() || raws[i].legacyCov
            a.coverUnknown = raws[i].legacyCov && a.coverers.isEmpty()
        }

        // ---- 牌面
        for (t in tiles) {
            t.face = if (!t.covered) Face.fromRegion(img, t.l, t.t, t.r, t.b)
                ?: Face.fromGeometry(img, t, unit, emptyList())
            else Face.fromGeometry(img, t, unit, t.coverers.map { tiles[it] })
        }

        return Analysis(w, h, unit, tiles, readTray(img))
    }

    /** 托盤：4 格，位於 x 190~530、y 152~262（寬 720 座標）。 */
    fun readTray(img: Img): List<TraySlot> {
        val out = ArrayList<TraySlot>()
        if (img.h < 262) return out
        for (k in 0 until 4) {
            val x0 = 190 + 85 * k
            val f = Face.fromRegion(img, x0, 152, x0 + 85, 262) ?: continue
            out.add(TraySlot(k, f))
        }
        return out
    }
}

/**
 * 標準化牌面：只取牌面米白色範圍，依牌面底色校正亮度（同一張牌在陰影中／托盤中亮度不同），
 * 區域平均縮成 [W]×[H] 的 RGB。被壓住的牌只有 [vis] 為 true 的格子有效。
 */
class Face(val v: IntArray, val vis: BooleanArray?) {
    /** 牌面在截圖中的範圍（除錯與幾何校正用） */
    var x0 = 0; var y0 = 0; var x1 = 0; var y1 = 0
    val full: Boolean get() = vis == null
    val visibleCells: Int get() = vis?.count { it } ?: (W * H)

    companion object {
        const val W = 24
        const val H = 30

        private fun isCream(c: Int): Boolean {
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            return mn > 185 && mx - mn < 35
        }

        /** 在區域內找米白色牌面，回傳完整牌面；找不到（不是牌）時回傳 null。 */
        fun fromRegion(img: Img, x0a: Int, y0a: Int, x1a: Int, y1a: Int): Face? {
            val x0 = max(0, x0a); val y0 = max(0, y0a); val x1 = min(img.w, x1a); val y1 = min(img.h, y1a)
            val rw = x1 - x0; val rh = y1 - y0
            if (rw < 20 || rh < 20) return null
            val rowC = IntArray(rh); val colC = IntArray(rw)
            var total = 0
            for (y in 0 until rh) for (x in 0 until rw) {
                if (isCream(img.px[(y0 + y) * img.w + x0 + x])) { rowC[y]++; colC[x]++; total++ }
            }
            if (total < 0.3f * rw * rh) return null
            var fy0 = -1; var fy1 = -1; var fx0 = -1; var fx1 = -1
            var nr = 0; var nc = 0
            for (y in 0 until rh) if (rowC[y] > 0.3f * rw) { if (fy0 < 0) fy0 = y; fy1 = y; nr++ }
            for (x in 0 until rw) if (colC[x] > 0.3f * rh) { if (fx0 < 0) fx0 = x; fx1 = x; nc++ }
            if (nr < 10 || nc < 10) return null
            return sample(img, x0 + fx0, y0 + fy0, x0 + fx1 + 1, y0 + fy1 + 1, null)
        }

        /** 被壓住的牌：用 (l,t)+unit 的固定比例定位牌面，壓在上面的牌所佔的格子標為看不到。 */
        fun fromGeometry(img: Img, t: Tile, unit: Float, over: List<Tile>): Face? {
            val fx0 = t.l + (Vision.FACE_X0 * unit).toInt()
            val fy0 = t.t + (Vision.FACE_Y0 * unit).toInt()
            val fx1 = fx0 + (Vision.FACE_W * unit).toInt()
            val fy1 = fy0 + (Vision.FACE_H * unit).toInt()
            if (fx0 < 0 || fy0 < 0 || fx1 > img.w || fy1 > img.h) return null
            val vis = BooleanArray(W * H) { true }
            val fw = (fx1 - fx0).toFloat(); val fh = (fy1 - fy0).toFloat()
            for (o in over) {
                // 上層牌本體加上它投在下層牌面上的陰影（約 0.06 unit）
                val pad = (0.06f * unit).toInt()
                val gx0 = ((o.l - pad - fx0) * W / fw).toInt()
                val gx1 = ((o.r + 2 - fx0) * W / fw).toInt() + 1
                val gy0 = ((o.t - pad - fy0) * H / fh).toInt()
                for (y in max(0, gy0) until H) for (x in max(0, gx0) until min(W, gx1)) vis[y * W + x] = false
            }
            return sample(img, fx0, fy0, fx1, fy1, vis)
        }

        private fun sample(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, vis: BooleanArray?): Face {
            // 牌面底色：看得到的米白色像素平均。陰影、托盤或過場會讓整張牌變暗，用底色把它拉回 235。
            var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
            val bw = max(1, x1 - x0); val bh = max(1, y1 - y0)
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val gx = (x - x0) * W / bw; val gy = (y - y0) * H / bh
                    if (vis == null || vis[gy * W + gx]) {
                        val c = img.px[y * img.w + x]
                        if (isCream(c)) { sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; n++ }
                    }
                    x += 2
                }
                y += 2
            }
            val kr = if (n > 20) 235f * n / sr.coerceAtLeast(1) else 1f
            val kg = if (n > 20) 235f * n / sg.coerceAtLeast(1) else 1f
            val kb = if (n > 20) 235f * n / sb.coerceAtLeast(1) else 1f
            val f = IntArray(W * H * 3)
            for (gy in 0 until H) for (gx in 0 until W) {
                val sx0 = x0 + gx * bw / W; val sx1 = max(sx0 + 1, x0 + (gx + 1) * bw / W)
                val sy0 = y0 + gy * bh / H; val sy1 = max(sy0 + 1, y0 + (gy + 1) * bh / H)
                var r = 0; var gg = 0; var b = 0; var m = 0
                for (yy in sy0 until sy1) for (xx in sx0 until sx1) {
                    val c = img.px[yy * img.w + xx]
                    r += (c shr 16) and 255; gg += (c shr 8) and 255; b += c and 255; m++
                }
                val o = (gy * W + gx) * 3
                f[o] = min(255, (r / m * kr).toInt()); f[o + 1] = min(255, (gg / m * kg).toInt()); f[o + 2] = min(255, (b / m * kb).toInt())
            }
            return Face(f, vis).also { it.x0 = x0; it.y0 = y0; it.x1 = x1; it.y1 = y1 }
        }
    }
}
