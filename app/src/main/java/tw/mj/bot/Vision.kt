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
    /** v2.2：牌面右上角有「IQ+N」藍色緞帶（加分牌）。緞帶的範圍在辨識時遮掉，所以和沒有緞帶的同種牌比得起來。 */
    var badge = false
    /**
     * v2.11：牌面中段有另一張牌的長上緣橫過（「接縫」）：這張牌其實被一張沒偵測到的牌疊到一部分
     * （12/07 log 093130：(480,821) 的二筒下半被熊貓 x2 疊住、(543,355) 的金魚框被糖果罐疊住，都被學成假種類）。
     * 只用來禁止拿它建立新種類，不改變「可點」的判斷。
     */
    var seam = false
    /** v2.2：立體格點判斷出的「同一層、左／右隔壁」的牌（索引）；null = 沒有格點資訊（規劃器改用舊的距離判斷）。 */
    var nbrL: List<Int>? = null
    var nbrR: List<Int>? = null
    /** v2.3：格點座標（半欄, 半列, 層）與所屬的格點群（-1 = 不在任何格點群）。同一群的座標可以直接相減。 */
    var gi = 0; var gj = 0; var gz = 0; var gc = -1
    /** v2.3：由格點掃描找到的牌（舊的邊線偵測沒找到：圖片牌、在陰影裡的牌、左上角被上層蓋住的牌）。 */
    var inferred = false

    val cx: Int get() = (l + r) / 2
    val cy: Int get() = (t + b) / 2
    val sideLocked: Boolean get() = leftN && rightN
    val free: Boolean get() = !covered && !sideLocked
    fun near(o: Tile) = abs(l - o.l) < 10 && abs(t - o.t) < 10
    override fun toString() = "($l,$t)"
}

class TraySlot(val index: Int, val face: Face)

/**
 * v2.2 立體格點（像人一樣看出「哪張牌在哪一層、哪一格」）：牌放在半格的格點上，每高一層畫面往左上偏。
 * log 中 976 幀、兩種關卡（花牌關、功夫熊貓活動關）兩兩位移統計：同列相鄰 129~130 / 125~126 px、同欄相鄰 158 / 152~153 px，
 * 常見位移全部可以分解成「半欄、半列的整數倍 + 整數層」：(−12,65)=往下半列高 1 層、(−23,131)=下一列高 2 層、
 * (95,37)=右一欄下半列高 3 層、(−118,92)=左一欄下半列低 1 層……每層偏移 = (−0.091×欄距, −0.086×列距)。
 */
class Lattice(val hc: Float, val hr: Float, val ox: Float, val oy: Float, private val tol: Float) {
    /** 所有層差的分解，依誤差排序：[半欄, 半列, 層差, 誤差 px] */
    private fun cands(a: Tile, o: Tile): List<FloatArray> {
        val dx = (o.l - a.l).toFloat(); val dy = (o.t - a.t).toFloat()
        val out = ArrayList<FloatArray>(11)
        for (z in -5..5) {
            val gx = (dx - z * ox) / hc; val gy = (dy - z * oy) / hr
            val rx = Math.round(gx); val ry = Math.round(gy)
            out.add(floatArrayOf(rx.toFloat(), ry.toFloat(), z.toFloat(), abs(gx - rx) * hc + abs(gy - ry) * hr))
        }
        out.sortBy { it[3] }
        return out
    }

    // 整個畫面的層數：由「不會混淆」的近鄰關係傳遞出每張牌的絕對層數，用來解決混淆的情形
    private var zTiles: List<Tile> = emptyList()
    private var zAbs: IntArray? = null

    /**
     * o 相對於 a 的 (半欄數, 半列數, 層差)；對不上格點回傳 null。
     * 每高 5 層的偏移量剛好接近「半欄＋半列」，所以 z 和 z±5 可能誤差差不多（log 174644 #395：
     * 浮在上面的六條，左邊那張是低 5 層還是高 1 層？）——這時用整個畫面推出的絕對層數決定。
     */
    fun rel(a: Tile, o: Tile): IntArray? {
        val c = cands(a, o)
        if (c[0][3] > tol) return null
        if (c[1][3] - c[0][3] >= 3f) return intArrayOf(c[0][0].toInt(), c[0][1].toInt(), c[0][2].toInt())
        val za = zOf(a) ?: return null; val zo = zOf(o) ?: return null
        val pick = c.firstOrNull { it[3] <= tol && it[2].toInt() == zo - za } ?: return null
        return intArrayOf(pick[0].toInt(), pick[1].toInt(), pick[2].toInt())
    }

    private var off: BooleanArray? = null

    /**
     * 不在格點上的偵測：附近（4 個半欄、4 個半列內）至少有 2 張牌，卻和每一張都對不上格點。
     * 真正的牌一定在格點上；對不上的多半是牌面圖案被當成牌（log 174644 #395：白板的紅色內框被偵測成一張牌，
     * 它旁邊浮在上面、實機點得動的六條因此被判成被夾住）。這種偵測不拿來判斷別的牌有沒有被壓、被夾。
     */
    fun offLattice(t: Tile): Boolean { val o = off ?: return false; val i = zTiles.indexOfFirst { it === t }; return i >= 0 && o[i] }

    private fun zOf(t: Tile): Int? {
        val z = zAbs ?: return null
        val i = zTiles.indexOfFirst { it === t }
        return if (i < 0 || z[i] == Int.MIN_VALUE) null else z[i]
    }

    /** 只用不混淆、而且距離近（左右 4 個半欄、上下 4 個半列以內）的關係，從每一群的第一張牌開始往外推。 */
    fun solveLayers(tiles: List<Tile>) {
        zTiles = tiles; zAbs = null
        val n = tiles.size
        val z = IntArray(n) { Int.MIN_VALUE }
        val edges = Array(n) { ArrayList<IntArray>() }
        val near = IntArray(n); val fits = IntArray(n)
        for (i in 0 until n) for (j in 0 until n) {
            if (i == j) continue
            if (abs(tiles[j].l - tiles[i].l) <= 4 * hc && abs(tiles[j].t - tiles[i].t) <= 4 * hr) {
                near[i]++
                if (cands(tiles[i], tiles[j])[0][3] <= tol) fits[i]++
            }
            val c = cands(tiles[i], tiles[j])
            if (c[0][3] > tol || c[1][3] - c[0][3] < 3f || abs(c[0][0]) > 4 || abs(c[0][1]) > 4) continue
            edges[i].add(intArrayOf(j, c[0][2].toInt(), c[0][0].toInt(), c[0][1].toInt()))
        }
        off = BooleanArray(n) { near[it] >= 2 && fits[it] == 0 }
        // v2.3：同時傳遞格點座標（半欄、半列），每一群各自一個原點；群編號存在 Tile.gc
        val gi = IntArray(n); val gj = IntArray(n); val gc = IntArray(n) { -1 }
        var comp = 0
        for (s in 0 until n) {
            if (z[s] != Int.MIN_VALUE) continue
            z[s] = 0; gc[s] = comp
            val q = ArrayDeque<Int>(); q.add(s)
            while (q.isNotEmpty()) {
                val i = q.removeFirst()
                for (e in edges[i]) if (z[e[0]] == Int.MIN_VALUE) {
                    z[e[0]] = z[i] + e[1]; gi[e[0]] = gi[i] + e[2]; gj[e[0]] = gj[i] + e[3]; gc[e[0]] = comp; q.add(e[0])
                }
            }
            comp++
        }
        zAbs = z
        for (i in 0 until n) {
            val t = tiles[i]
            t.gi = gi[i]; t.gj = gj[i]; t.gz = z[i]; t.gc = if (off!![i]) -1 else gc[i]
        }
    }

    /**
     * v2.3：加入格點掃描找到的牌（座標已經是主群的座標）。舊偵測的牌沿用 [solveLayers] 的結果，
     * 掃描找到的牌一定在格點上、層數就是它的座標 —— 不重跑傳遞，舊的牌判斷結果不會因此改變。
     */
    fun adopt(all: List<Tile>) {
        val oldT = zTiles; val oldZ = zAbs ?: return; val oldOff = off ?: return
        val n = all.size
        val z = IntArray(n); val o = BooleanArray(n)
        for (i in 0 until n) {
            val t = all[i]
            val k = oldT.indexOfFirst { it === t }
            if (k >= 0) { z[i] = oldZ[k]; o[i] = oldOff[k] }
            else { z[i] = if (t.gc >= 0) t.gz else Int.MIN_VALUE; o[i] = false }
        }
        zTiles = all; zAbs = z; off = o
    }

    companion object {
        /** 欄距、列距：同一幀裡同列（上緣差 ≤ 2 px）相鄰或隔一欄、同欄相鄰或隔一列的牌位移中位數；
         *  量不到時（log 中 2.6% 的幀）用 1.22u、1.485u。不跨幀記憶，結果只取決於這一張截圖。 */
        fun estimate(tiles: List<Tile>, unit: Float): Lattice {
            val dxs = ArrayList<Float>(); val dys = ArrayList<Float>()
            for (a in tiles) for (b in tiles) {
                val dx = b.l - a.l; val dy = b.t - a.t
                if (abs(dy) <= 2) {
                    if (dx >= 1.10f * unit && dx <= 1.40f * unit) dxs.add(dx.toFloat())
                    else if (dx >= 2.20f * unit && dx <= 2.80f * unit) dxs.add(dx / 2f)
                }
                if (abs(dx) <= 2) {
                    if (dy >= 1.35f * unit && dy <= 1.70f * unit) dys.add(dy.toFloat())
                    else if (dy >= 2.70f * unit && dy <= 3.40f * unit) dys.add(dy / 2f)
                }
            }
            dxs.sort(); dys.sort()
            val c = if (dxs.isNotEmpty()) dxs[dxs.size / 2] else 1.22f * unit
            val r = if (dys.isNotEmpty()) dys[dys.size / 2] else 1.485f * unit
            return Lattice(c / 2, r / 2, -0.091f * c, -0.086f * r, 0.08f * unit)
        }
    }
}

class Analysis(
    val w: Int, val h: Int, val unit: Float, val tiles: List<Tile>, val tray: List<TraySlot>,
    /** 托盤容量（格數）：平常 4；Revive 若加長托盤會量到 5 */
    val trayCap: Int = 4,
    /** v2.3：邊線偵測找到的張數（其餘是格點掃描補上的，見 [Tile.inferred]） */
    val seeds: Int = tiles.size,
    /** v2.3：格點掃描的結果（log 用；沒有執行時 null） */
    val scan: LatticeScan.Result? = null,
    /** v2.7：畫面上有關卡的托盤（[Vision.trayVisible]） */
    val trayVisible: Boolean = true
) {
    /** Vita 的 Out of space 彈窗內有 4 張縮小的托盤示意牌（unit≈77，正常盤面 101~108）。 */
    val looksLikeOutOfSpace: Boolean get() = seeds in 3..5 && unit < 90f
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
    /** 上層牌水平重疊至少 0.25 格才算壓住。v2.2 試過 0.08 格：log 中 105 次成功點擊有 9 次會被誤判成被壓住，所以維持 0.25。 */
    @JvmStatic var COVER_OVERLAP = 0.25f
    /**
     * v2.2 立體格點模型（log 083726 實測）：牌放在半格的格點上（半欄 ≈ 0.62u、半列 ≈ 0.76u），每高一層畫面往左上偏
     * (−0.116u, −0.134u)。上層牌 B 壓住 A ⇔ 兩者的格點範圍重疊 ⇔ B 最多往右半欄、往下半列。
     * 換算成畫面：B 在 A 右邊 ≥ 0.60u、或在 A 下方 ≥ 0.76u 時，一定是「隔壁欄／下一列、只是比較高」的牌，
     * 畫面上疊到一點邊但不會壓住（例：083726 #676 菊花右邊被高 3 層的鳶尾疊到 0.2u，遊戲中可點）。
     * 舊規則只看重疊量，同一個位置會因為 unit 量測差 5% 而時而壓住、時而沒壓住。
     */
    const val COVER_MAX_DX = 0.60f
    const val COVER_MAX_DY = 0.76f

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

    /** 盤面底色（深綠）：通用邊線判斷時，邊線內側不能是底色 */
    private fun bgGreen(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return g > r + 12 && g >= b && (r + g + b) / 3 < 130
    }

    /**
     * 從 (l,t) 起算的牌面範圍內，是否有連續 4 列以上、每列 ≥ 9 成寬都是深色（牌的側邊，亮度 < 75）或底色：表示框跨了兩張牌。
     * 量測（log 中的盤面）：這種假偵測的深色帶 7 列；被上層牌壓住的真牌，框內只有 1 列描邊。
     * 牌面上的字（例如「三」的橫畫）不會寬到 9 成；紅色的圖片牌（亮度約 100）也不算深色。
     */
    /**
     * v2.11：上緣是不是「上層牌陰影的那條線」（12/07 log 093130，IQ+6 向日葵和它右邊的金魚草）：上層牌底下的陰影是一條
     * 深色線，下面接一條較亮的帶子，再下面 10～15 px 才是這張牌真正的深色描邊、然後才是（被陰影壓暗的）牌面。
     * 舊版把第一條線當成上緣，整張牌框高 13 px，牌面錯位 → 認不得，還被學成新的「線上種類」。
     * 在上緣下方 6～18 px 找第二條幾乎全黑、很均勻的線（中間要先有較亮的帶子）；找到就把上緣移到那條線。
     * 真正的上緣下方是牌面（陰影裡是由暗漸亮），不會再出現一條全黑的線。只看牌面左側 40%（右上角可能有 IQ 緞帶）。
     */
    private fun refineTop(img: Img, l: Int, t: Int, unit: Float): Int {
        val xa = max(0, l + 6); val xb = min(img.w - 1, l + (0.40f * unit).toInt())
        if (xb - xa < 10) return t
        fun rowStat(y: Int): IntArray {
            var sum = 0; var mx = 0; var n = 0
            var x = xa
            while (x < xb) {
                val c = img.px[y * img.w + x]
                val v = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
                sum += v; if (v > mx) mx = v; n++; x += 2
            }
            return intArrayOf(sum / max(1, n), mx)
        }
        var sawLight = false
        for (y in t + 2..min(img.h - 6, t + 18)) {
            val (mean, mx) = rowStat(y).let { it[0] to it[1] }
            if (mean >= 60) { sawLight = true; continue }
            if (y >= t + 6 && sawLight && mean < 30 && mx < 60) {
                // 這條深線的最後一列（下一列開始變亮）就是新的上緣
                var yy = y
                while (yy + 1 < min(img.h, t + 24) && rowStat(yy + 1)[0] < 30) yy++
                // 下面要是牌面：3～12 px 內要變亮
                val below = (yy + 3..min(img.h - 1, yy + 12)).any { rowStat(it)[0] >= 90 }
                return if (below) yy else t
            }
        }
        return t
    }

    private fun spansTwoTiles(img: Img, l: Int, t: Int, unit: Float): Boolean {
        val xa = l + (0.06f * unit).toInt(); val xb = min(img.w - 1, l + (1.10f * unit).toInt())
        val ya = t + (0.25f * unit).toInt(); val yb = min(img.h - 1, t + (1.30f * unit).toInt())
        if (xb - xa < 10) return false
        var run = 0
        for (y in ya until yb) {
            var non = 0; var n = 0
            var x = xa
            while (x < xb) {
                val c = img.px[y * img.w + x]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                if ((r + g + b) / 3 < 75 || bgGreen(c)) non++
                n++; x += 2
            }
            // 牌的側邊（立體厚度）是 6~10 px 的深色帶；上層牌的描邊只有 1~3 px（那是「被壓住」，不是跨兩張牌）
            run = if (non >= 0.9f * n) run + 1 else 0
            if (run >= 4) return true
        }
        return false
    }

    /**
     * 牌旁邊 [xa0, xb0) 這一條（牌面中段的高度）有多少比例「不是盤面底色」：旁邊有沒有東西（鄰牌、下層牌）。
     * v2.2：旁邊的牌面常常是彩色圖案（藍色花瓣）或在上層牌的陰影裡（深灰），舊版只認米白／紅色，
     * 會把確實有鄰牌的一側當成空的（103744 #1 五筒左邊的藍花牌）。改成「不是盤面底色」就算。
     */
    private fun sideFrac(img: Img, top: Int, bot: Int, xa0: Int, xb0: Int, unit: Float): Float {
        val w = img.w; val px = img.px
        val xa = max(0, xa0); val xb = min(w, xb0)
        if (xb - xa < 3) return 0f
        var tot = 0; var hit = 0
        var y = top + (0.4f * unit).toInt()
        while (y < bot - (0.4f * unit).toInt() && y < img.h) {
            var x = xa
            while (x < xb) {
                val c = px[y * w + x]
                tot++; if (tileLike(c) || !bgGreen(c)) hit++
                x += 3
            }
            y += 6
        }
        return if (tot == 0) 0f else hit.toFloat() / tot
    }

    /** v2.3：格點掃描（[LatticeScan]）開關，測試比較新舊結果用；實機一律開。 */
    @JvmStatic var scanEnabled = true
    /** 最近一次分析的格點掃描結果（log 用） */
    @Volatile var lastScan: LatticeScan.Result? = null

    private fun tileLike(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        return (mn > 120 && mx - mn < 40) || (r > 85 && r - g > 45)
    }

    private class Run(val y: Int, val x0: Int, val x1: Int)

    /**
     * 圖片牌的後備偵測。這裡刻意不改動舊的「暗邊／米白」種子與格點掃描：
     * 那兩個模型對遮擋推理很可靠，卻不適合把圖片內的彩色線條當作候選。
     *
     * 本方法只接受完整的彩色矩形框：上、左、右三邊都要長而連續。
     * 所以它能補亮綠竹框、木框、金框等滿版圖片牌，卻不會把一條圖案線、文字或舊牌的陰影塞進格點模型。
     */
    private fun colouredPictureTiles(img: Img, y0: Int, y1: Int, unit: Float, wf: Int, hf: Int, known: List<Tile>): List<Tile> {
        val w = img.w; val h = img.h; val px = img.px
        fun diff(a: Int, b: Int): Int =
            abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) + abs((a and 255) - (b and 255))
        fun chroma(c: Int): Int {
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            return max(r, max(g, b)) - min(r, min(g, b))
        }
        fun edge(out: Int, inside2: Int, inside4: Int): Boolean =
            diff(out, inside2) >= 115 && diff(inside2, inside4) <= 135 && max(chroma(inside2), chroma(inside4)) >= 48
        fun top(x: Int, y: Int) = y >= 3 && y + 4 < h && edge(px[(y - 3) * w + x], px[(y + 2) * w + x], px[(y + 4) * w + x])
        fun left(x: Int, y: Int) = x >= 3 && x + 4 < w && edge(px[y * w + x - 3], px[y * w + x + 2], px[y * w + x + 4])
        fun right(x: Int, y: Int) = x >= 4 && x + 3 < w && edge(px[y * w + x + 3], px[y * w + x - 2], px[y * w + x - 4])
        fun fraction(a: Int, b: Int, step: Int, hit: (Int) -> Boolean): Float {
            var n = 0; var yes = 0; var q = a
            while (q < b) { n++; if (hit(q)) yes++; q += step }
            return if (n == 0) 0f else yes.toFloat() / n
        }
        val out = ArrayList<Tile>()
        val minRun = (0.72f * unit).toInt(); val maxRun = (1.25f * unit).toInt()
        for (y in max(y0, 3) until min(y1, h - 5)) {
            var x = 0
            while (x < w - 5) {
                if (!top(x, y)) { x++; continue }
                val start = x
                while (x < w - 5 && top(x, y)) x++
                val end = x
                if (end - start !in minRun..maxRun) continue
                var bestX = -1; var best = 0f
                for (lx in max(3, start - (0.18f * unit).toInt()) until start + 2) {
                    val f = fraction(y + (0.12f * hf).toInt(), y + (0.72f * hf).toInt(), 2) { yy -> left(lx, yy) }
                    if (f > best) { best = f; bestX = lx }
                }
                if (bestX < 0 || best < 0.55f) continue
                val t = y; val l = bestX
                if (l + wf >= w || t + hf >= h) continue
                val topScore = fraction(l + (0.12f * wf).toInt(), l + (0.88f * wf).toInt(), 2) { xx -> top(xx, t) }
                val rightScore = fraction(t + (0.12f * hf).toInt(), t + (0.88f * hf).toInt(), 2) { yy -> right(l + wf, yy) }
                // 以三條完整邊確認，而非接受任兩條：可排除花牌圖案中剛好形成的彩色小框。
                // 下緣常被下一排牌蓋住，不作必要條件；上、左、右必須都清楚可見。
                if (topScore < 0.70f || best < 0.82f || rightScore < 0.70f) continue
                if (known.any { abs(it.l - l) < 0.16f * unit && abs(it.t - t) < 0.16f * unit } ||
                    out.any { abs(it.l - l) < 0.25f * unit && abs(it.t - t) < 0.25f * unit }) continue
                // v2.5：離已知的牌不到 0.3 格（不是另一個格位：相鄰格位至少差半欄 0.6u 或半列 0.75u），
                // 又不在它的左上方（同一格位高一層 = 往左上偏 (−0.11u,−0.13u)）→ 是那張牌的內框，不是另一張牌。
                // 2026-12-05 Lv.6 左下角的企鵝：金色內框在牌的 (+9,+19) 處被當成第二張牌，還判成「壓住」真正的企鵝。
                if (known.any { k -> abs(k.l - l) < 0.30f * unit && abs(k.t - t) < 0.30f * unit && !(l < k.l - 3 && t < k.t - 3) }) continue
                out.add(Tile(l, t, l + wf, t + hf))
            }
        }
        return out
    }

    // 重複使用的工作陣列：Bot 只有一條分析執行緒，避免每輪配置 3~4 個 1.1M 元素的陣列（GC 壓力）。
    private var bufN = 0
    private lateinit var dark: BooleanArray
    private lateinit var bright: BooleanArray
    private lateinit var ribbon: BooleanArray
    private lateinit var lumA: IntArray
    private lateinit var tm: BooleanArray
    private lateinit var lm: BooleanArray
    private lateinit var tmG: BooleanArray
    private lateinit var lmG: BooleanArray

    private fun ensure(n: Int) {
        if (n == bufN) { tm.fill(false); lm.fill(false); tmG.fill(false); lmG.fill(false); return }
        bufN = n
        dark = BooleanArray(n); bright = BooleanArray(n); ribbon = BooleanArray(n); lumA = IntArray(n)
        tm = BooleanArray(n); lm = BooleanArray(n); tmG = BooleanArray(n); lmG = BooleanArray(n)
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
    /** 除錯用：設定 (x0,y0,x1,y1) 後，analyze 會把這個範圍內的上緣、種子寫進 [dbgOut]（正式執行時是 null） */
    @JvmStatic var dbg: IntArray? = null
    @JvmStatic val dbgOut = StringBuilder()

    @Synchronized
    fun analyze(img: Img): Analysis {
        val w = img.w; val h = img.h
        val px = img.px
        ensure(w * h)
        var ribbonN = 0
        for (i in 0 until w * h) {
            val c = px[i]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            dark[i] = mx < 115 && g <= r + 15 && r < 100   // 排除深綠色的條子
            bright[i] = mn > 222
            val rb = b >= 180 && b - r >= 80 && b - g >= 50 && r <= 150     // IQ 緞帶（寬鬆版，只用來接續上緣）
            ribbon[i] = rb
            if (rb) ribbonN++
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
                // v2.2 通用邊線（不管牌面是什麼）：深色描邊（亮度 < 80），內側 3、5 px 明顯比較亮，而且不是盤面底色。
                // 用來偵測 (1) 上層牌投下陰影、牌面上緣不是亮白色的牌；(2) 圖片牌（金框、木框、整張圖片的牌，
                // 牌面不是米白色）。log 172534 #1051：盤面約 27 張牌只偵測到 11 張，圖片牌一張都沒有。
                // 另存在 tmG/lmG：牌的大小（unit）、舊的「被壓住」後備判斷都只用原本的邊線，結果與 v2.1 相同。
                if (!tm[i] && lumA[i] < 80 && lumA[i + 3 * w] >= lumA[i] + 55 && lumA[i + 5 * w] >= lumA[i] + 55 && !bgGreen(px[i + 5 * w])) tmG[i] = true
                if (!lm[i] && lumA[i] < 80 && lumA[i + 3] >= lumA[i] + 55 && lumA[i + 5] >= lumA[i] + 55 && !bgGreen(px[i + 5])) lmG[i] = true
            }
        }

        val runs = ArrayList<Run>()
        val runsAll = ArrayList<Run>()     // v2.2：含通用邊線
        for (y in y0 until y1) {
            var x = 0
            while (x < w) {
                if (tm[y * w + x]) {
                    val s = x
                    while (x < w && tm[y * w + x]) x++
                    if (x - s >= 12) runs.add(Run(y, s, x))
                } else x++
            }
            // v2.2：IQ 加分緞帶蓋住上緣右半段（緞帶上方的描邊是灰的、下面是藍的，不是邊線）→ 上緣只剩一半長、整張牌偵測不到
            // （log 中 232 次緞帶有 210 次是這樣）。已經開始的上緣遇到「下方 3、6 px 都是緞帶藍」就接著延伸過去。
            x = 0
            while (x < w) {
                val i0 = y * w + x
                if (tm[i0] || tmG[i0]) {
                    val s = x
                    fun rib(xx: Int) = ribbon[(y + 3) * w + xx] && ribbon[(y + 6) * w + xx]
                    while (x < w) {
                        if (tm[y * w + x] || tmG[y * w + x] || (x > s && rib(x))) { x++; continue }
                        // 牌面和緞帶之間有幾 px 的過渡色：8 px 內接得上緞帶就跳過去
                        val jump = (x + 1..min(w - 1, x + 8)).firstOrNull { rib(it) } ?: break
                        x = jump
                    }
                    if (x - s >= 12) runsAll.add(Run(y, s, x))
                } else x++
            }
        }

        val longs = runs.map { it.x1 - it.x0 }.filter { it >= 60 }.sorted()
        val unit = if (longs.isEmpty()) 110f else longs[longs.size / 2].toFloat()
        val wf = (unit * 1.18f).toInt()
        val hf = (unit * 1.40f).toInt()

        val cands = ArrayList<Run>()
        dbg?.let { d -> for (rn in runs + runsAll) if (rn.y in d[1]..d[3] && rn.x0 in d[0]..d[2]) dbgOut.append("run y=${rn.y} x=${rn.x0}..${rn.x1} len=${rn.x1 - rn.x0} ${if (rn in runs) "tm" else "all"}\n") }
        for (rn in runs + runsAll) {
            val len = rn.x1 - rn.x0
            if (len < 0.8f * unit || len > 1.15f * unit) continue
            if (cands.any { abs(it.y - rn.y) < 6 && abs(it.x0 - rn.x0) < 10 }) continue
            cands.add(rn)
        }

        class Raw(val l: Int, val t: Int, val r: Int, val b: Int, val legacyCov: Boolean, val ln: Boolean, val rn: Boolean, val runX1: Int)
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
            var leftGeneric = false
            if (best < 0.5f) {
                leftGeneric = true
                // v2.2：原本的左緣找不到時，再用通用邊線找一次（陰影中的牌、圖片牌）
                for (x in max(0, c.x0 - (0.15f * unit).toInt()) until c.x0 - 2) {
                    if (x + 2 >= w) break
                    var n = 0
                    for (y in ya until yb) { val i = y * w + x; if (lm[i] || lm[i + 1] || lm[i + 2] || lmG[i] || lmG[i + 1] || lmG[i + 2]) n++ }
                    val f = n.toFloat() / max(1, yb - ya)
                    if (f > best) { best = f; bx = x }
                }
            }
            if (best < 0.5f || bx < 0) continue

            val left = bx
            // v2.11：上層牌的陰影線（12/07 log 093130：IQ+6 加分牌和它右邊的牌被框高了 13 px）
            val top = refineTop(img, left, c.y, unit)
            val right = left + wf; val bot = top + hf
            if (right >= w || bot >= h) continue
            if (raws.any { abs(it.l - left) < 10 && abs(it.t - top) < 10 }) continue
            // v2.2：只靠通用邊線找到的上緣（下面不是亮白牌面），可能是「上層牌蓋住下層牌」的交界，而不是一張牌的上緣：
            // 這時框出來的「牌面」會跨過下層牌的底邊。真正的牌面從上緣到 1.3 格內不會有一整列（≥ 9 成寬）都不是牌面的顏色。
            val strongTop = (c.x0 until c.x1).count { x -> tm[c.y * w + x] } >= 0.5f * (c.x1 - c.x0)
            if ((!strongTop || leftGeneric) && spansTwoTiles(img, left, top, unit)) continue

            // 舊版的「從牌外伸入的上緣 / 左上角」判斷保留為後備：壓在上面的牌偵測不到時仍能知道它被壓住。
            val ix0 = left + 8; val ix1 = right - 4
            val iy0 = top + 8; val iy1 = bot - 8
            var cov = false
            for (o in runs) {
                if (o.y < iy0 || o.y > iy1) continue
                // v2.2：和下面的覆蓋關係用同一個格點限制（隔壁欄、下一列的高層牌不算壓住）
                if (o.y - top >= COVER_MAX_DY * unit || o.x0 - left >= COVER_MAX_DX * unit) continue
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
                // v2.8（使用者 12/06 截圖：收尾剩 4 張，上面那張衣櫃圖片牌被判「壓於?」、規劃器一直 RECHECK）：
                // 圖片裡的直線（衣櫃的側板）也是「從牌面頂端開始的左緣線」。真的從上方伸進來的牌，那條線在這張牌的
                // 上緣之上也看得到（那張牌的上緣比這張高）；只在牌面裡面的線不算。
                val head = (0.15f * unit).toInt()
                val above0 = max(0, top - (0.3f * unit).toInt()); val above1 = top - 2
                loop@ for (x in ix0 until ix1) {
                    var n = 0; var nh = 0
                    for (y in iy0 until iy1) if (lm[y * w + x]) { n++; if (y - iy0 < head) nh++ }
                    if (nh > 0.5f * head && n >= 0.5f * unit) {
                        var na = 0
                        for (y in above0 until above1) if (lm[y * w + x] || (x > 0 && lm[y * w + x - 1]) || (x + 1 < w && lm[y * w + x + 1])) na++
                        if (above1 > above0 && na >= 0.4f * (above1 - above0)) { cov = true; break@loop }
                    }
                }
            }

            val ln = sideFrac(img, top, bot, left - (0.3f * unit).toInt(), left - 3, unit) > 0.6f
            val rnb = sideFrac(img, top, bot, right + (0.05f * unit).toInt(), right + (0.35f * unit).toInt(), unit) > 0.6f
            dbg?.let { d -> if (left in d[0]..d[2] && top in d[1]..d[3]) dbgOut.append("seed ($left,$top) cov=$cov run=${c.x0}..${c.x1}@${c.y}\n") }
            raws.add(Raw(left, top, right, bot, cov, ln, rnb, c.x1))
        }

        // v2.2：圖片牌的外框與裡面的圖框都會形成邊線，可能在同一張牌偵測出兩個左上角（內層的在外層右下方不到 0.25 格）。
        // 真正疊放的牌，下層牌的左上角會被上層牌蓋住、偵測不到，所以這種「巢狀」的偵測一定是同一張牌：只留外層。
        // v2.11（12/07 log 093130：最上層的 IQ+6 向日葵 (306,378) 疊在 (288,354) 那張牌上，往右下錯開 18、24 px，
        // 被這條規則當成「圖片框」刪掉 → 最上面、完全沒被壓住的牌不見了，下面那張變成「被不知道的牌壓住」）：
        // 圖片的內框一定在外框裡面，所以內層的上緣不會超過外層牌的右緣；超過的是另一張疊在上面的牌，不算巢狀。
        val nested = raws.indices.filter { j -> raws.indices.any { k -> k != j &&
            raws[j].l - raws[k].l in 0..(0.25f * unit).toInt() && raws[j].t - raws[k].t in 0..(0.25f * unit).toInt() &&
            raws[j].runX1 <= raws[k].r + 4 &&
            (raws[j].l != raws[k].l || raws[j].t != raws[k].t || j > k) } }.toHashSet()
        if (nested.isNotEmpty()) { val keep = raws.filterIndexed { j, _ -> j !in nested }; raws.clear(); raws.addAll(keep) }

        val seeds = raws.map { Tile(it.l, it.t, it.r, it.b) }
        val lat = Lattice.estimate(seeds, unit)
        lat.solveLayers(seeds)

        // ---- v2.3 格點掃描：對每個格點、每一層驗證「這裡有沒有一張牌」，補上邊線偵測漏掉的牌（見 LatticeScan）
        // Out of space 彈窗的 4 張縮小示意牌（unit≈77）不是盤面，不掃描
        val popup = seeds.size in 3..5 && unit < 90f
        val scan = if (scanEnabled && !popup) LatticeScan.scan(img, seeds, lat, wf, hf, y0, y1, ribbon, ribbonN) else null
        lastScan = scan
        val structural = if (scan == null || scan.added.isEmpty()) seeds else seeds + scan.added
        if (structural !== seeds) lat.adopt(structural)
        // 圖片牌只在格點／遮擋模型完成後補入，不能反過來改變其種子與層級推論。
        val pictures = if (popup) emptyList() else colouredPictureTiles(img, y0, y1, unit, wf, hf, structural)
        val tiles = if (pictures.isEmpty()) structural else structural + pictures
        if (tiles !== structural) lat.adopt(tiles)
        val legacyCov = BooleanArray(tiles.size) { it < raws.size && raws[it].legacyCov }
        // v2.11：接縫（見 Tile.seam）：牌面中段（上緣下 0.3 格到底邊上 0.25 格）有一條橫過 6 成寬以上的上緣
        for (t in tiles) {
            val ya = t.t + (0.30f * unit).toInt(); val yb = t.b - (0.25f * unit).toInt()
            val xa = t.l + 6; val xb = t.r - 6
            t.seam = runsAll.any { o -> o.y in ya..yb && min(o.x1, xb) - max(o.x0, xa) >= 0.6f * unit }
        }
        val sideL = BooleanArray(tiles.size) { if (it < raws.size) raws[it].ln else sideFrac(img, tiles[it].t, tiles[it].b, tiles[it].l - (0.3f * unit).toInt(), tiles[it].l - 3, unit) > 0.6f }
        val sideR = BooleanArray(tiles.size) { if (it < raws.size) raws[it].rn else sideFrac(img, tiles[it].t, tiles[it].b, tiles[it].r + (0.05f * unit).toInt(), tiles[it].r + (0.35f * unit).toInt(), unit) > 0.6f }

        // ---- 覆蓋關係（v2.0）：一張牌只有「上緣與左上角都看得到」才會被偵測到，所以若 B 的上緣落在 A 的牌面
        // 內部，B 一定畫在 A 的上面 → B 壓住 A。這是由偵測到的幾何直接推得，不靠邊線長度門檻（舊版差 1 px
        // 就漏判，實機 log 中約 9% 的「可點」牌其實被壓住）。
        // v2.2：位移對得上立體格點時，直接用格點判斷（高 1 層以上、而且左右、上下都在半格以內才算壓住）；
        // 對不上時（假偵測、誤差大）才用重疊量的門檻。
        for ((i, a) in tiles.withIndex()) {
            for ((j, o) in tiles.withIndex()) {
                if (i == j || lat.offLattice(o)) continue
                // v2.3：兩張都在同一個格點群 → 直接用格點座標判斷（高 1 層以上、左右上下都在半格以內），不管畫面上誰的上緣比較低。
                // 格點掃描會找到「上緣被上層牌蓋住」的牌，壓住它的牌在它的上方（例：樓梯狀疊牌，每往下一階低一層）；
                // 舊規則只看上緣在它牌面裡的牌，這種會漏掉。
                if (a.gc >= 0 && a.gc == o.gc && (a.inferred || o.inferred)) {
                    if (o.gz - a.gz >= 1 && abs(o.gi - a.gi) <= 1 && abs(o.gj - a.gj) <= 1) a.coverers.add(j)
                    continue
                }
                if (o.t <= a.t + 0.08f * unit || o.t >= a.b - 0.12f * unit) continue
                val ov = min(o.r, a.r - 4) - max(o.l, a.l + 8)
                if (ov <= 0) continue
                val r = lat.rel(a, o)
                val covers = if (r != null) r[2] >= 1 && abs(r[0]) <= 1 && abs(r[1]) <= 1
                    else o.t - a.t < COVER_MAX_DY * unit && o.l - a.l < COVER_MAX_DX * unit && ov >= COVER_OVERLAP * unit
                if (covers) a.coverers.add(j)
            }
            a.covered = a.coverers.isNotEmpty() || legacyCov[i]
            a.coverUnknown = legacyCov[i] && a.coverers.isEmpty()
        }

        // ---- 左右被夾：像素取樣只知道「旁邊有牌面顏色」，但那常常是「下層」的牌（上層牌疊在半格錯開的下層牌上）；
        // 下層的牌不會擋住左右。要求同一層的鄰位（同一列、相距 PITCH）上確實有偵測到的牌，或該鄰位的左上角
        // 被「可能在更上層」的牌擋住（看不到但可能有牌）；鄰位在螢幕外，或明明看得到卻沒有牌，就不算被夾。
        // v2.1：A 自己壓住的牌在 A 的下層，不可能擋住 A 同一層的鄰位——v2.0 把它們也算進去，log 083726
        // 的 #624（白板）、#738（菊花）因此被判成被夾住，托盤裡明明有同種牌卻重開。
        // v2.2：用立體格點判斷：同一層（層差 0）、隔壁一欄、上下錯開不到一列的牌才會夾住；
        // 擋住鄰位左上角的牌如果比 A 低（層差 < 0），它會畫在鄰位牌的下面，不可能把鄰位的牌藏起來
        // （log 中 212 次成功點擊有 4 次被舊規則誤判成被夾住，都是這種情形）。
        fun slotBlocked(i: Int, dir: Int): Boolean {
            val a = tiles[i]
            val sl = a.l + dir * 2f * lat.hc
            if (sl + 0.5f * wf < 0 || sl + 0.5f * wf > w) return false
            for (j in tiles.indices) {
                if (j == i || lat.offLattice(tiles[j])) continue
                val r = lat.rel(a, tiles[j])
                if (r != null) { if (r[2] == 0 && r[0] == 2 * dir && abs(r[1]) <= 1) return true }
                else if (abs(tiles[j].t - a.t) <= 0.15f * unit && abs(tiles[j].l - sl) <= 0.2f * unit) return true
            }
            val cx = sl + 0.12f * unit; val cy = a.t + 0.12f * unit
            return tiles.indices.any { j ->
                val o = tiles[j]
                j != i && i !in o.coverers && !lat.offLattice(o) && o.l < cx && cx < o.r && o.t < cy && cy < o.b &&
                    (lat.rel(a, o)?.let { it[2] >= 1 } ?: true)
            }
        }
        for ((i, t) in tiles.withIndex()) {
            t.leftN = sideL[i] && slotBlocked(i, -1)
            t.rightN = sideR[i] && slotBlocked(i, +1)
            fun nbrs(dir: Int) = tiles.indices.filter { j -> j != i && lat.rel(t, tiles[j])?.let { it[2] == 0 && it[0] == 2 * dir && abs(it[1]) <= 1 } == true }
            t.nbrL = nbrs(-1); t.nbrR = nbrs(+1)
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
        // v2.2：可點的牌被別的牌「稍微」疊到（遊戲裡仍可點）時，牌面遮掉被疊到的部分再辨識，否則混進別張牌的圖案
        // （log 083726 #676 菊花右邊被高 3 層的鳶尾疊到 → 距離 19.8、不確定；#676 一筒右上角被高 3 層的藍鈴花疊到 → 26）。
        // 哪些牌畫在它上面由立體格點決定（層數比它高）；對不上格點時沿用舊規則（上緣在它牌面內的牌）。
        // 疊上來的範圍 = 那張牌的牌面，加上它右邊、下面的立體邊與陰影（約 0.10u、0.12u）。
        for ((i, t) in tiles.withIndex()) {
            if (t.covered) continue
            var f = t.face ?: continue
            var changed = false
            for ((j, o) in tiles.withIndex()) {
                if (j == i) continue
                val r = lat.rel(t, o)
                val above = if (r != null) r[2] >= 1 else o.t > t.t + 0.08f * unit && o.t < t.b - 0.12f * unit
                if (!above) continue
                val ox0 = o.l + g[0].toInt() - 3; val oy0 = o.t + g[1].toInt() - 3
                val ox1 = o.l + (g[0] + g[2] + 0.10f * unit).toInt(); val oy1 = o.t + (g[1] + g[3] + 0.12f * unit).toInt()
                val mx0 = max(f.x0, ox0); val my0 = max(f.y0, oy0); val mx1 = min(f.x1, ox1); val my1 = min(f.y1, oy1)
                if (mx1 - mx0 <= 2 || my1 - my0 <= 2) continue
                f = f.masked(mx0, my0, mx1, my1); changed = true
            }
            // 偵測不到的牌也會疊上來（它的上緣藏在別張牌的陰影裡，例：#676 一筒右邊、高 2 層的隔壁牌）：牌面右側 35% 內有一條
            // 「左緣線」（深色描邊、右邊是亮的牌面）連續 ≥ 0.3 個牌面高 → 那是另一張牌的左邊，從那裡往右遮到它的底部（＋立體邊）。
            // 隔壁欄的高層牌最多疊進來約 0.35 個牌寬；牌面圖案在右側 35% 內不會有這麼長的「深色左緣＋右邊米白」直線
            // （白板的外框會被當成疊上來而遮掉右邊一小條，其餘部分仍足以辨識）。
            val fw = f.x1 - f.x0; val fh = f.y1 - f.y0
            val ya = max(0, f.y0 + (0.10f * fh).toInt()); val yb = min(y1 - 1, f.y1 - 2)
            for (x in f.x0 + (0.65f * fw).toInt() until min(w - 3, f.x1 - 4)) {
                var run = 0; var start = -1; var bestRun = 0; var bestStart = -1; var bestEnd = -1
                for (y in ya until yb) {
                    val k = y * w + x
                    if (lm[k] || lm[k + 1] || lmG[k] || lmG[k + 1]) {
                        if (run == 0) start = y; run++
                        if (run > bestRun) { bestRun = run; bestStart = start; bestEnd = y }
                    } else run = 0
                }
                if (bestRun >= 0.30f * fh) {
                    f = f.masked(x - 3, bestStart - 6, f.x1, bestEnd + (0.15f * unit).toInt()); changed = true
                    break
                }
            }
            if (changed) t.face = f
        }

        // v2.2：「IQ+N」加分緞帶（藍底黃字，蓋住牌面右上角約 0.7u×0.33u）：遮掉再辨識，否則加分牌會被當成不確定或新種類
        // （log 中 976 幀有 244 次緞帶，一般的藍色花最多 57 個「緞帶藍」像素、沒有黃字；緞帶約 1,400 藍＋300 黃）。
        for (t in tiles) {
            val box = badgeBox(img, t, unit) ?: continue
            t.badge = true
            t.face = t.face?.masked(box[0], box[1], box[2], box[3])
        }

        // 托盤的「圖片牌」後備判讀只在盤面上真的有牌時才用：首頁的「Vita」標誌剛好落在托盤格的位置，會被當成一張牌
        return Analysis(w, h, unit, tiles, readTray(img, pictureFallback = tiles.size >= 2), trayCapacity(img), seeds.size, scan, trayVisible(img))
    }

    /** IQ 緞帶的範圍（x0,y0,x1,y1），沒有緞帶回傳 null。只看牌的右上角：緞帶固定在那裡。 */
    fun badgeBox(img: Img, t: Tile, unit: Float): IntArray? {
        val x0 = max(0, t.l + (0.30f * unit).toInt()); val x1 = min(img.w, t.r + (0.15f * unit).toInt())
        val y0 = max(0, t.t - (0.10f * unit).toInt()); val y1 = min(img.h, t.t + (0.55f * unit).toInt())
        var blue = 0; var yellow = 0
        var bx0 = Int.MAX_VALUE; var by0 = Int.MAX_VALUE; var bx1 = -1; var by1 = -1
        for (y in y0 until y1) for (x in x0 until x1) {
            val c = img.px[y * img.w + x]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            if (b >= 190 && b - r >= 100 && b - g >= 60 && r <= 140) {
                blue++
                if (x < bx0) bx0 = x; if (x > bx1) bx1 = x; if (y < by0) by0 = y; if (y > by1) by1 = y
            } else if (r >= 220 && g >= 190 && b <= 170) yellow++
        }
        if (blue < 0.04f * unit * unit || yellow < 0.004f * unit * unit) return null
        if (badgeStrict && !creamBody(img, t, unit)) return null
        return intArrayOf(bx0 - 3, by0 - 3, bx1 + 4, by1 + 4)
    }

    /** v2.5 開關（比較用） */
    @JvmStatic var badgeStrict = true

    /**
     * v2.5：緞帶只出現在一般（米白牌面）的牌上。圖片牌（2026-12-05 Lv.6 的企鵝）有藍天、淺藍框和金色飾邊，
     * 會被當成緞帶而遮掉右上角 → 同一畫面的企鵝湊不出完整牌面當原型，永遠是「不確定」、從來不點。
     * 牌身左下（緞帶不會到的地方）米白比例：實測緞帶牌 0.65~0.73，企鵝 0.08~0.15。
     */
    fun creamBody(img: Img, t: Tile, unit: Float): Boolean {
        var cream = 0; var tot = 0
        val ya = t.t + (0.75f * unit).toInt(); val yb = min(img.h, t.t + (1.35f * unit).toInt())
        val xa = max(0, t.l + (0.10f * unit).toInt()); val xb = min(img.w, t.l + (0.55f * unit).toInt())
        var y = ya
        while (y < yb) {
            var x = xa
            while (x < xb) {
                val c = img.px[y * img.w + x]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                tot++; if (mn > 185 && mx - mn < 35) cream++
                x += 2
            }
            y += 2
        }
        return tot > 0 && cream >= 0.30f * tot
    }

    /** 托盤：第 k 格位於 x 190+85k ~ 275+85k、y 152~262（寬 720 座標）；容量由 [trayCapacity] 量測。 */
    fun readTray(img: Img, pictureFallback: Boolean = true): List<TraySlot> {
        val out = ArrayList<TraySlot>()
        if (img.h < 262) return out
        for (k in 0 until trayCapacity(img)) {
            val x0 = 190 + 85 * k
            // 牌面取「包含格子中心的那一段連續米白色」：隔壁格的牌只隔 4 px 暗縫，舊版會把它的邊也框進來
            // （白板在托盤中單獨時距離 0、旁邊放了牌就變 28）。
            var f = Face.fromWindow(img, x0 - 4, 146, x0 + 89, 268, x0 + 42, 200, 60, 110)
            val fx0 = 191 + (82.5f * k).toInt()      // 實測各格牌面左緣：191、273、356（間距約 82.5）
            if (f == null && pictureFallback && slotOccupied(img, fx0)) {
                // v2.2：圖片牌（金框、木框、整張圖）沒有米白色牌面，舊版會把這格當成空的 → 托盤張數少算一張，
                // 可能讓規劃器以為還能再放一張而塞滿。改用托盤格固定位置取牌面（實測 78×96：x 191+82.5k 起、y 153~249）。
                f = Face.fromRect(img, fx0, 153, fx0 + 78, 249)
            }
            if (f == null) continue
            out.add(TraySlot(k, f))
        }
        return out
    }

    /** 托盤格裡有沒有牌：空格是深色（棕／紫，偶爾有小亮點）；有牌時中央一大片是亮的（牌面或圖片）。 */
    fun slotOccupied(img: Img, fx0: Int): Boolean {
        var n = 0; var hit = 0
        for (y in 170 until 236 step 3) for (x in fx0 + 10 until fx0 + 68 step 3) {
            if (y >= img.h || x >= img.w) continue
            val c = img.px[y * img.w + x]
            val lum = (((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)) / 3
            n++; if (lum > 120) hit++
        }
        return n > 0 && hit >= 0.35f * n
    }

    /**
     * v2.7：收尾用的後備偵測。整張圖片的牌（例如 12/06 截圖的杯子蛋糕牌）上緣沒有米白色牌面，一般的邊線偵測抓不到，
     * 盤面只剩這種牌時會被當成「沒有牌」→ bot 停在「等待」。這裡在盤面範圍內找「不是綠色底色」的連通區塊，
     * 大小像一張牌（寬 80～200、高 100～240、填滿 ≥ 70%）就回傳 [l,t,r,b]（寬 720 座標）。只在一般偵測沒有牌、托盤看得到時使用。
     */
    fun loneTiles(img: Img): List<IntArray> {
        val w = img.w; val h = img.h; val step = 4
        val y0 = 270; val y1 = h - 200
        val gw = w / step; val gh = (y1 - y0) / step
        if (gw <= 0 || gh <= 0) return emptyList()
        val fg = BooleanArray(gw * gh)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val c = img.px[(y0 + gy * step) * w + gx * step]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            // 盤面底色：綠／青綠（含花紋的深淺變化）
            val bg = g >= r + 8 && g + 10 >= b && (r + g + b) / 3 < 150
            fg[gy * gw + gx] = !bg
        }
        val seen = BooleanArray(fg.size)
        val out = ArrayList<IntArray>()
        val q = IntArray(fg.size)
        for (s0 in fg.indices) {
            if (!fg[s0] || seen[s0]) continue
            var qh = 0; var qt = 0; q[qt++] = s0; seen[s0] = true
            var minX = gw; var maxX = 0; var minY = gh; var maxY = 0; var n = 0
            while (qh < qt) {
                val c = q[qh++]; val cx = c % gw; val cy = c / gw; n++
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx; if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                if (cx > 0 && fg[c - 1] && !seen[c - 1]) { seen[c - 1] = true; q[qt++] = c - 1 }
                if (cx < gw - 1 && fg[c + 1] && !seen[c + 1]) { seen[c + 1] = true; q[qt++] = c + 1 }
                if (cy > 0 && fg[c - gw] && !seen[c - gw]) { seen[c - gw] = true; q[qt++] = c - gw }
                if (cy < gh - 1 && fg[c + gw] && !seen[c + gw]) { seen[c + gw] = true; q[qt++] = c + gw }
            }
            val bw = (maxX - minX + 1) * step; val bh = (maxY - minY + 1) * step
            val fill = n.toFloat() / ((maxX - minX + 1) * (maxY - minY + 1))
            if (bw in 80..200 && bh in 100..240 && fill >= 0.7f && bh > bw)
                out.add(intArrayOf(minX * step, y0 + minY * step, (maxX + 1) * step, y0 + (maxY + 1) * step))
        }
        return out
    }

    /**
     * v2.7：畫面上有沒有關卡的托盤（上方的深棕色 4 格框）。只有關卡畫面有；過關畫面、首頁、配對對手、
     * 廣告結束畫面都沒有。log 085739：這些畫面上偶爾讀到 1 張「牌」（截圖預覽縮圖、頭像），舊版就當成新關卡
     * 開始錄影，下一張圖又判「過關？」，存下一堆 0 秒的影片。
     * 判斷：托盤框右邊的橘色直邊（y 180／207／235 至少兩列），邊的左側是托盤內部（深棕或牌），右側是綠色桌面（綠 ≥ 紅）。
     */
    fun trayVisible(img: Img): Boolean {
        if (img.w < 700 || img.h < 300) return false
        var rows = 0
        for (y in intArrayOf(180, 207, 235)) {
            var hit = false
            for (x in 505 until 560) {
                val c = img.px[y * img.w + x]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                // 橘色邊；托盤 3 張時的綠色光暈；部分活動關卡的藍色光暈
                val border = (r in 105..185 && g in 60..130 && b in 15..95 && r - b > 45) || (g > 170 && r < 150 && b < 130 && g - r > 60) ||
                    (b > 200 && g > 150 && r < 120) || (b > 170 && r > 130 && g < 100)
                if (!border) continue
                val o = img.px[y * img.w + minOf(img.w - 1, x + 14)]
                val or = (o shr 16) and 255; val og = (o shr 8) and 255
                val ins = img.px[y * img.w + x - 14]
                val ir = (ins shr 16) and 255; val ig = (ins shr 8) and 255; val ib = ins and 255
                val inside = (ir * 299 + ig * 587 + ib * 114) / 1000 < 120 || (ir > 190 && ig > 190 && ib > 180) || ig - ir > 40 || ib - ir > 40 || (ib > 70 && ir > 50 && ig < 30)
                if (og >= or && inside) { hit = true; break }
            }
            if (hit) rows++
        }
        return rows >= 2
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

    /** v2.2：把畫面上 (x0,y0)~(x1,y1) 範圍內的格子標成看不到（IQ 緞帶）。 */
    fun masked(mx0: Int, my0: Int, mx1: Int, my1: Int): Face {
        val nv = vis?.copyOf() ?: BooleanArray(W * H) { true }
        val bw = max(1, x1 - x0).toFloat(); val bh = max(1, y1 - y0).toFloat()
        val gx0 = max(0, ((mx0 - x0) * W / bw).toInt()); val gx1 = min(W, ((mx1 - x0) * W / bw).toInt() + 1)
        val gy0 = max(0, ((my0 - y0) * H / bh).toInt()); val gy1 = min(H, ((my1 - y0) * H / bh).toInt() + 1)
        for (gy in gy0 until gy1) for (gx in gx0 until gx1) nv[gy * W + gx] = false
        return Face(v, nv).also { it.x0 = x0; it.y0 = y0; it.x1 = x1; it.y1 = y1; it.measured = measured }
    }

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
                // 上層牌本體（牌面＋右邊、下面的立體邊）加上它投在下層牌面上的陰影（約 0.06 unit）。
                // v2.3：壓在上面的牌也可能在它的上方（格點掃描找到的「上緣被蓋住」的牌，例如樓梯狀疊牌），
                // 所以上下左右都用上層牌實際的範圍，不再一律遮到牌面底部。
                val pad = (0.06f * unit).toInt()
                val gx0 = ((o.l - pad - fx0) * W / fw).toInt()
                val gx1 = ((o.l + (1.27f * unit).toInt() + 2 - fx0) * W / fw).toInt() + 1
                val gy0 = ((o.t - pad - fy0) * H / fh).toInt()
                val gy1 = ((o.t + (1.56f * unit).toInt() + pad - fy0) * H / fh).toInt() + 1
                for (y in max(0, gy0) until min(H, gy1)) for (x in max(0, gx0) until min(W, gx1)) vis[y * W + x] = false
            }
            return sample(img, fx0, fy0, fx1, fy1, if (partial) vis else null)
        }

        /** 兩張牌面都看得到的格子（null = 全部看得到）。 */
        fun bothVisible(a: Face, b: Face): BooleanArray? = when {
            a.vis == null -> b.vis
            b.vis == null -> a.vis
            else -> BooleanArray(W * H) { a.vis[it] && b.vis[it] }
        }

        /** v2.2：固定範圍的牌面（托盤裡的圖片牌：沒有米白色可以找邊）。 */
        fun fromRect(img: Img, x0: Int, y0: Int, x1: Int, y1: Int): Face? =
            if (x0 < 0 || y0 < 0 || x1 > img.w || y1 > img.h || x1 - x0 < 20 || y1 - y0 < 20) null else sample(img, x0, y0, x1, y1, null)

        private fun sample(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, vis: BooleanArray?): Face {
            // 牌面底色：看得到的米白色像素平均。陰影、托盤或過場會讓整張牌變暗，用底色把它拉回 235。
            var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
            // v2.3：被點過、但被夾住的牌，遊戲會把整張蓋上一層灰（米白 245 → 約 145，各色等比例變暗，log 20261205 #1986 起
            // 「Locked by left and right」之後的發、梅）。沒有米白色時，改用「大片、不飽和的灰」當底色拉回 235。
            var gr = 0L; var gg = 0L; var gb = 0L; var ng = 0; var tot = 0
            val bw = max(1, x1 - x0); val bh = max(1, y1 - y0)
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val gx = (x - x0) * W / bw; val gy = (y - y0) * H / bh
                    if (vis == null || vis[gy * W + gx]) {
                        val c = img.px[y * img.w + x]
                        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                        if (isCream(c)) { sr += r; sg += g; sb += b; n++ }
                        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                        if (mx - mn < 24 && mn >= 90 && mx <= 215) { gr += r; gg += g; gb += b; ng++ }
                        tot++
                    }
                    x += 2
                }
                y += 2
            }
            if (n <= 20 && ng >= 0.35f * tot && ng > 20) { sr = gr; sg = gg; sb = gb; n = ng }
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
