package tw.mj.bot

import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.min

/**
 * v2.0 牌面辨識：「視覺樣本」與「遊戲牌種」分開。
 *
 * 舊版（v1.x）在執行中用單一門檻把相似的截圖聚成「種類」，同一個門檻同時決定了「看起來像」與「遊戲上可以配」：
 *  - 門檻太嚴 → 同一張牌因陰影／裁切被拆成多種（log：二萬 5 種、8 條 2 種），托盤明明可配卻判成死局；
 *  - 門檻太鬆（v1.5 的色相距離 + 門檻 50）→ 不同牌被合併（log 184916/190327：4 筒=5 筒、4 筒=二萬、
 *    同色花牌全部合成一種），bot 以為能配，實際塞滿托盤 → Out of space。
 *  - 樣本會一直加入（每種 8 個），相近樣本串接後種類會越長越大（chaining）。
 *
 * 現在：
 *  1. 內建圖庫 [BANK]（assets/tiles.bin）：從 13 份實機 log、約 7,700 張人工核對過的牌面建立，
 *     每種遊戲牌種（36 種：筒/條 1~9、萬 1~3、中發白、12 種花）保存 12 個多樣化樣本。
 *     遊戲規則已由 log 實證：同色但不同圖案的花「不能」互配（藍蘭+藍鳶尾、黃向日葵束+黃海芋、海芋+百合
 *     放進托盤都沒有消除），所以每種圖案就是一個獨立牌種。
 *  2. 只有「最接近的種類距離 ≤ [SURE_D] 且 比第二接近的『不同』種類至少近 [SURE_MARGIN]」才算確定（SURE）。
 *     留一場 log 交叉驗證（每場只用其他場的樣本）：7,740 張牌面，SURE 涵蓋 98.97%，錯誤 0。
 *     其餘為 WEAK（不確定）：不拿來配對，交給重新辨識。
 *  3. 遊戲換了牌面或出現圖庫沒有的牌（例如四萬、風牌）：建立「線上種類」，但只以第一個樣本為原型、
 *     新樣本必須和原型很接近才加入（不串接）。寧可拆成兩種（只會少看到一對），絕不合併成一種（會塞滿托盤）。
 *  4. 遊戲本身的回饋才能合併：bot 把線上種類 X 放入托盤，畫面確認它和托盤中的 Y 被消掉，才把 X 記為 Y 的別名。
 */
object TileBank {
    const val SURE_D = 18f
    const val SURE_MARGIN = 6f
    /** 超過這個距離就不像任何已知牌（新牌面、或兩張牌疊在一起的錯誤裁切） */
    const val NONE_D = 30f
    /** 線上種類：新樣本與原型的距離 */
    private const val ONLINE_JOIN = 8f
    private const val ONLINE_MAX_SAMPLES = 6
    const val ONLINE_BASE = 100

    private const val CW = Face.W / 2
    private const val CH = Face.H / 2

    enum class Conf { SURE, WEAK, NONE }

    class Recog(val cls: Int, val d1: Float, val second: Int, val d2: Float, val conf: Conf) {
        val sure: Boolean get() = conf == Conf.SURE
        override fun toString() = "#$cls/%.0f".format(d1) + if (conf != Conf.SURE) "?" else ""
    }

    private class Tpl(val cls: Int, val v: IntArray) {
        val coarse = IntArray(CW * CH * 3).also { c ->
            for (y in 0 until CH) for (x in 0 until CW) for (k in 0 until 3) {
                c[(y * CW + x) * 3 + k] = (v[((2 * y) * Face.W + 2 * x) * 3 + k] + v[((2 * y) * Face.W + 2 * x + 1) * 3 + k] +
                    v[((2 * y + 1) * Face.W + 2 * x) * 3 + k] + v[((2 * y + 1) * Face.W + 2 * x + 1) * 3 + k]) / 4
            }
        }
    }

    private val names = ArrayList<String>()
    private val tpls = ArrayList<Tpl>()
    /** 內建圖庫的種類數；>= 它的編號是線上學到的 */
    var bankClasses = 0; private set
    val loaded: Boolean get() = bankClasses > 0

    // ---- 線上種類
    private val online = ArrayList<Tpl>()
    private val onlineProto = HashMap<Int, IntArray>()
    private var nextOnline = ONLINE_BASE
    /** 遊戲回饋確認的別名：線上種類 → 實際種類 */
    private val alias = HashMap<Int, Int>()

    fun name(cls: Int): String = when {
        cls < 0 -> "?"
        cls < names.size -> names[cls]
        else -> "N${cls - ONLINE_BASE}"
    }
    fun canonical(cls: Int): Int { var c = cls; var g = 0; while (g++ < 8) { c = alias[c] ?: return c }; return c }
    val onlineClasses: Int get() = onlineProto.size

    @Synchronized
    fun load(ins: InputStream) {
        val d = DataInputStream(ins.buffered())
        val magic = ByteArray(4); d.readFully(magic)
        require(String(magic) == "MJTB") { "tiles.bin: bad magic" }
        val ver = d.readInt(); require(ver == 1) { "tiles.bin: version $ver" }
        val w = d.readInt(); val h = d.readInt(); require(w == Face.W && h == Face.H) { "tiles.bin: face ${w}x$h" }
        val nc = d.readInt()
        names.clear(); tpls.clear()
        repeat(nc) { names.add(d.readUTF()) }
        val nt = d.readInt()
        val buf = ByteArray(w * h * 3)
        repeat(nt) {
            val c = d.readShort().toInt()
            d.readFully(buf)
            tpls.add(Tpl(c, IntArray(buf.size) { buf[it].toInt() and 255 }))
        }
        bankClasses = nc
        resetOnline()
    }

    @Synchronized
    fun resetOnline() { online.clear(); onlineProto.clear(); alias.clear(); nextOnline = ONLINE_BASE }

    /** 兩張牌面的距離：只比內部（去掉最外一圈），±1 格對齊取最小；有 vis 時只比看得到的格子。 */
    fun dist(a: IntArray, b: IntArray, vis: BooleanArray?): Float {
        var best = Float.MAX_VALUE
        for (dy in -1..1) for (dx in -1..1) {
            var s = 0L; var n = 0
            for (y in 1 until Face.H - 1) {
                val by = y + dy
                for (x in 1 until Face.W - 1) {
                    if (vis != null && !vis[y * Face.W + x]) continue
                    val bx = x + dx
                    val oa = (y * Face.W + x) * 3; val ob = (by * Face.W + bx) * 3
                    s += abs(a[oa] - b[ob]) + abs(a[oa + 1] - b[ob + 1]) + abs(a[oa + 2] - b[ob + 2])
                    n++
                }
            }
            if (n > 0) best = min(best, s.toFloat() / (n * 3))
        }
        return best
    }

    private fun coarseOf(f: Face): Pair<IntArray, BooleanArray?> {
        val v = f.v; val vis = f.vis
        val c = IntArray(CW * CH * 3); val cv = if (vis == null) null else BooleanArray(CW * CH)
        for (y in 0 until CH) for (x in 0 until CW) {
            val i00 = (2 * y) * Face.W + 2 * x; val i01 = i00 + 1; val i10 = i00 + Face.W; val i11 = i10 + 1
            for (k in 0 until 3) c[(y * CW + x) * 3 + k] = (v[i00 * 3 + k] + v[i01 * 3 + k] + v[i10 * 3 + k] + v[i11 * 3 + k]) / 4
            if (cv != null) cv[y * CW + x] = vis!![i00] && vis[i01] && vis[i10] && vis[i11]
        }
        return c to cv
    }

    /**
     * 辨識一張牌面。粗比對（12×15、不對齊）挑出最可能的幾種，再對這些種類的樣本做完整比對；
     * 確定與否由完整比對的距離和與次佳種類的差距決定。
     */
    @Synchronized
    fun classify(f: Face): Recog {
        val all = if (online.isEmpty()) tpls else tpls + online
        if (all.isEmpty()) return Recog(-1, Float.MAX_VALUE, -1, Float.MAX_VALUE, Conf.NONE)
        if (f.vis != null && f.visibleCells < 0.2f * Face.W * Face.H) return Recog(-1, Float.MAX_VALUE, -1, Float.MAX_VALUE, Conf.NONE)
        val (c, cv) = coarseOf(f)
        val coarseBest = HashMap<Int, Float>()
        for (t in all) {
            var s = 0L; var n = 0
            for (i in 0 until CW * CH) {
                if (cv != null && !cv[i]) continue
                val o = i * 3
                s += abs(c[o] - t.coarse[o]) + abs(c[o + 1] - t.coarse[o + 1]) + abs(c[o + 2] - t.coarse[o + 2]); n++
            }
            val d = if (n == 0) Float.MAX_VALUE else s.toFloat() / (n * 3)
            val k = canonical(t.cls)
            if (d < (coarseBest[k] ?: Float.MAX_VALUE)) coarseBest[k] = d
        }
        val ranked = coarseBest.entries.sortedBy { it.value }
        val cut = ranked.first().value + 14f
        val shortlist = ranked.filterIndexed { i, e -> i < 4 || e.value <= cut }.map { it.key }.toHashSet()
        val per = HashMap<Int, Float>()
        for (t in all) {
            val k = canonical(t.cls)
            if (k !in shortlist) continue
            val d = dist(f.v, t.v, f.vis)
            if (d < (per[k] ?: Float.MAX_VALUE)) per[k] = d
        }
        val r = per.entries.sortedBy { it.value }
        val b1 = r[0]; val b2 = r.getOrNull(1)
        val d2 = b2?.value ?: Float.MAX_VALUE
        val conf = when {
            b1.value <= SURE_D && d2 - b1.value >= SURE_MARGIN -> Conf.SURE
            b1.value <= NONE_D -> Conf.WEAK
            else -> Conf.NONE
        }
        return Recog(b1.key, b1.value, b2?.key ?: -1, d2, conf)
    }

    /** 建立線上種類（只能用完整、穩定的牌面），回傳新編號。 */
    @Synchronized
    fun addOnline(f: Face): Int {
        require(f.full)
        val id = nextOnline++
        onlineProto[id] = f.v
        online.add(Tpl(id, f.v))
        return id
    }

    /** 線上種類收集互補樣本：只有和「原型」很接近才加入，避免串接。 */
    @Synchronized
    fun rememberOnline(cls: Int, f: Face) {
        val proto = onlineProto[cls] ?: return
        if (!f.full) return
        if (online.count { it.cls == cls } >= ONLINE_MAX_SAMPLES) return
        if (dist(f.v, proto, null) <= ONLINE_JOIN && online.filter { it.cls == cls }.all { dist(f.v, it.v, null) > 2f }) online.add(Tpl(cls, f.v))
    }

    /** 遊戲確認 [a] 與 [b] 是同一種（放入托盤後被一起消掉）。只接受「線上種類 → 其他種類」。 */
    @Synchronized
    fun confirmSame(a: Int, b: Int): Boolean {
        val ca = canonical(a); val cb = canonical(b)
        if (ca == cb) return false
        val (from, to) = when {
            ca >= ONLINE_BASE -> ca to cb
            cb >= ONLINE_BASE -> cb to ca
            else -> return false          // 兩個內建種類：圖庫已人工核對，不因單次回饋合併
        }
        alias[from] = to
        return true
    }

    /** 匯出 log 用：每種一張代表牌面（內建 + 線上）。 */
    @Synchronized
    fun sheetFaces(): List<Pair<String, IntArray>> {
        val out = ArrayList<Pair<String, IntArray>>()
        val seen = HashSet<Int>()
        for (t in tpls) if (seen.add(t.cls)) out.add(name(t.cls) to t.v)
        for (t in online) if (seen.add(t.cls)) out.add((name(t.cls) + (alias[t.cls]?.let { "=" + name(canonical(it)) } ?: "")) to t.v)
        return out
    }
}
