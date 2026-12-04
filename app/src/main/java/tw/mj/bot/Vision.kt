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
    var leftN: Boolean = false, var rightN: Boolean = false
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

class Analysis(
    val w: Int, val h: Int, val unit: Float, val tiles: List<Tile>, val tray: List<TraySlot>,
    /** 托盤容量（格數）：平常 4；Revive 若加長托盤會量到 5 */
    val trayCap: Int = 4
) {
    /** Vita 的 Out of space 彈窗內有 4 張縮小的托盤示意牌（unit≈77，正常盤面 101~108）。 */
    val looksLikeOutOfSpace: Boolean get() = tiles.size in 3..5 && unit < 90f
}

object Vision {
    const val W = 720

    // 牌面座標相對於「上緣左端 (l,t)」與牌寬 unit 的固定比例：v2.1 以邊線量測 7,886 張完整牌面的中位數。
    // 只在同一幀沒有足夠的可點牌可量測時使用（被壓住的牌看不到完整牌面，只能用幾何方式定位）。
    const val FACE_X0 = 0.038f
    const val FACE_Y0 = 0.028f
    const val FACE_W = 1.181f
    const val FACE_H = 1.457f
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

        val tiles = raws.map { Tile(it.l, it.t, it.r, it.b) }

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

        // ---- 左右被夾：像素取樣只知道「旁邊有牌面顏色」，但那常常是「下層」的牌（上層牌疊在半格錯開的下層牌上）；
        // 下層的牌不會擋住左右。要求同一層的鄰位（同一列、相距 PITCH）上確實有偵測到的牌，或該鄰位的左上角
        // 被「可能在更上層」的牌擋住（看不到但可能有牌）；鄰位在螢幕外，或明明看得到卻沒有牌，就不算被夾。
        // v2.1：A 自己壓住的牌在 A 的下層，不可能擋住 A 同一層的鄰位——v2.0 把它們也算進去，log 083726
        // 的 #624（白板）、#738（菊花）因此被判成被夾住，托盤裡明明有同種牌卻重開。
        fun slotBlocked(i: Int, dir: Int): Boolean {
            val a = tiles[i]
            val sl = a.l + dir * PITCH * unit
            if (sl + 0.5f * wf < 0 || sl + 0.5f * wf > w) return false
            if (tiles.indices.any { j -> j != i && abs(tiles[j].t - a.t) <= 0.15f * unit && abs(tiles[j].l - sl) <= 0.2f * unit }) return true
            val cx = sl + 0.12f * unit; val cy = a.t + 0.12f * unit
            return tiles.indices.any { j ->
                val o = tiles[j]
                j != i && i !in o.coverers && o.l < cx && cx < o.r && o.t < cy && cy < o.b
            }
        }
        for ((i, t) in tiles.withIndex()) {
            t.leftN = raws[i].ln && slotBlocked(i, -1)
            t.rightN = raws[i].rn && slotBlocked(i, +1)
        }

        // ---- 牌面（v2.1）：可點／只被夾住的牌，以偵測到的左上角為錨點找「連續」的米白色欄、列，
        // 停在牌與牌之間的邊線上——不再用 unit 推算的矩形去框（unit 估錯 3 px 就會框進隔壁的牌，
        // 手機上 9 筒、8 筒、白板因此從 SURE 掉到 19~34，見工程報告 v2.1）。
        // 同一個盤面所有牌一樣大：量到的牌面必須和這一幀的中位數一致（±4%），否則視為量錯（例如右邊緊貼著
        // 另一張牌、邊線只有 1~2 px），改用中位數幾何。
        val meas = arrayOfNulls<Face>(tiles.size)
        for ((i, t) in tiles.withIndex()) if (!t.covered) meas[i] = Face.fromTile(img, t.l, t.t, unit)
        val ok = meas.indices.filter { meas[it] != null }
        fun med(f: (Int) -> Float): Float = ok.map(f).sorted()[ok.size / 2]
        val g: FloatArray = if (ok.size >= 3) floatArrayOf(
            med { (meas[it]!!.x0 - tiles[it].l).toFloat() }, med { (meas[it]!!.y0 - tiles[it].t).toFloat() },
            med { (meas[it]!!.x1 - meas[it]!!.x0).toFloat() }, med { (meas[it]!!.y1 - meas[it]!!.y0).toFloat() })
        else floatArrayOf(FACE_X0 * unit, FACE_Y0 * unit, FACE_W * unit, FACE_H * unit)
        for (i in ok) {
            val f = meas[i]!!; val t = tiles[i]
            val consistent = abs((f.x1 - f.x0) - g[2]) <= 0.04f * g[2] && abs((f.y1 - f.y0) - g[3]) <= 0.04f * g[3] &&
                abs((f.x0 - t.l) - g[0]) <= 4f && abs((f.y0 - t.t) - g[1]) <= 4f
            if (consistent) t.face = f
        }
        // 被壓住的牌、量不到或量得不一致的牌：用同一幀實測的中位數位置與大小
        for (t in tiles) {
            if (t.face != null) continue
            t.face = Face.fromGeometry(img, t, unit, g, t.coverers.map { tiles[it] }, partial = t.covered)
        }

        return Analysis(w, h, unit, tiles, readTray(img), trayCapacity(img))
    }

    /** 托盤：第 k 格位於 x 190+85k ~ 275+85k、y 152~262（寬 720 座標）；容量由 [trayCapacity] 量測。 */
    fun readTray(img: Img): List<TraySlot> {
        val out = ArrayList<TraySlot>()
        if (img.h < 262) return out
        for (k in 0 until trayCapacity(img)) {
            val x0 = 190 + 85 * k
            // 牌面取「包含格子中心的那一段連續米白色」：隔壁格的牌只隔 4 px 暗縫，舊版會把它的邊也框進來
            // （白板在托盤中單獨時距離 0、旁邊放了牌就變 28）。
            val f = Face.fromWindow(img, x0 - 4, 146, x0 + 89, 268, x0 + 42, 200, 60, 110) ?: continue
            out.add(TraySlot(k, f))
        }
        return out
    }

    /**
     * 托盤容量：托盤框右端的橘色邊（無光暈時約 131,99,61）或滿 3 張時的亮綠光暈邊所在位置。
     * 平常在 x≈530 → 4 格。Revive 會在托盤示意圖多畫一個「+」格；若遊戲因此把托盤加長，右端會往右移，
     * 這裡就會量到 5。量不到時保守回傳 4。
     */
    fun trayCapacity(img: Img): Int {
        if (img.w < 700 || img.h < 262) return 4
        val y = 207
        var right = -1
        for (x in 440 until min(img.w, 700)) {
            val c = img.px[y * img.w + x]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val border = (r in 105..175 && g in 75..130 && b in 35..95 && r - b > 45) || (g > 170 && r < 150 && b < 130 && g - r > 60)
            if (border) right = x
        }
        if (right < 0) return 4
        val cap = Math.round((right - 190) / 85f)
        return cap.coerceIn(4, 6)
    }
}

/**
 * 標準化牌面：只取牌面米白色範圍，依牌面底色校正亮度（同一張牌在陰影中／托盤中亮度不同），
 * 區域平均縮成 [W]×[H] 的 RGB。被壓住的牌只有 [vis] 為 true 的格子有效。
 */
class Face(val v: IntArray, val vis: BooleanArray?) {
    /** 牌面在截圖中的範圍（除錯與幾何校正用） */
    var x0 = 0; var y0 = 0; var x1 = 0; var y1 = 0
    /** true = 由牌面邊線實際量到；false = 依幾何推算（被壓住、或量不到） */
    var measured = false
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

        /** 一個像素是否為牌面底色（米白）。 */
        private fun creamAt(img: Img, x: Int, y: Int) = isCream(img.px[y * img.w + x])

        /**
         * 以 (ax, ay) 為錨點，在視窗內找牌面：欄的米白比例（取牌面中段的列）≥ 3% 的「連續」範圍，
         * 列同理。牌與牌之間的邊線是 0%，牌面內部最暗的欄／列也有 6% 以上（實機 log 量測）。
         * 回傳 null：錨點附近不是牌面、或量到的大小不合理。
         */
        fun fromWindow(img: Img, wx0a: Int, wy0a: Int, wx1a: Int, wy1a: Int, ax: Int, ay: Int, minW: Int, maxW: Int): Face? {
            val wx0 = max(0, wx0a); val wy0 = max(0, wy0a); val wx1 = min(img.w, wx1a); val wy1 = min(img.h, wy1a)
            if (wx1 - wx0 < 20 || wy1 - wy0 < 20 || ax !in wx0 until wx1 || ay !in wy0 until wy1) return null
            // 欄：用錨點上下各 40% 視窗高的列來算
            val hy0 = max(wy0, ay - (0.40f * (wy1 - wy0)).toInt()); val hy1 = min(wy1, ay + (0.40f * (wy1 - wy0)).toInt())
            fun colFrac(x: Int): Float { var n = 0; for (y in hy0 until hy1) if (creamAt(img, x, y)) n++; return n.toFloat() / max(1, hy1 - hy0) }
            var cx = ax
            if (colFrac(cx) < THR) cx = (ax - 6..ax + 6).firstOrNull { it in wx0 until wx1 && colFrac(it) >= THR } ?: return null
            var fx0 = cx; while (fx0 - 1 >= wx0 && colFrac(fx0 - 1) >= THR) fx0--
            var fx1 = cx + 1; while (fx1 < wx1 && colFrac(fx1) >= THR) fx1++
            val fw = fx1 - fx0
            if (fw < minW || fw > maxW) return null
            // 列：只用找到的牌面範圍內、去掉左右 6% 的欄
            val vx0 = fx0 + fw * 6 / 100; val vx1 = fx1 - fw * 6 / 100
            fun rowFrac(y: Int): Float { var n = 0; for (x in vx0 until vx1) if (creamAt(img, x, y)) n++; return n.toFloat() / max(1, vx1 - vx0) }
            var cy = ay
            if (rowFrac(cy) < THR) cy = (ay - 6..ay + 6).firstOrNull { it in wy0 until wy1 && rowFrac(it) >= THR } ?: return null
            var fy0 = cy; while (fy0 - 1 >= wy0 && rowFrac(fy0 - 1) >= THR) fy0--
            var fy1 = cy + 1; while (fy1 < wy1 && rowFrac(fy1) >= THR) fy1++
            val fh = fy1 - fy0
            // 牌面長寬比約 1.23（實機 124×153）；差太多代表跨過了邊線或被特效遮住
            if (fh < fw * 1.05f || fh > fw * 1.45f) return null
            return sample(img, fx0, fy0, fx1, fy1, null).also { it.measured = true }
        }

        private const val THR = 0.03f

        /** 完整牌面（可點或只被左右夾住的牌）：以偵測到的左上角為錨點。 */
        fun fromTile(img: Img, l: Int, t: Int, unit: Float): Face? =
            fromWindow(img, l - 3, t - 3, l + (1.45f * unit).toInt(), t + (1.80f * unit).toInt(),
                l + (0.55f * unit).toInt(), t + (0.70f * unit).toInt(), (0.85f * unit).toInt(), (1.40f * unit).toInt())

        /**
         * 被壓住的牌：牌面位置／大小 [g] = (左上角到牌面的位移 dx, dy, 寬, 高)，取自同一幀可點牌的實測中位數；
         * 壓在上面的牌所佔的格子標為看不到。
         */
        fun fromGeometry(img: Img, t: Tile, unit: Float, g: FloatArray, over: List<Tile>, partial: Boolean): Face? {
            val fx0 = t.l + g[0].toInt()
            val fy0 = t.t + g[1].toInt()
            val fx1 = fx0 + g[2].toInt()
            val fy1 = fy0 + g[3].toInt()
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
            return sample(img, fx0, fy0, fx1, fy1, if (partial) vis else null)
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
