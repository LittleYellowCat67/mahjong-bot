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
    /** v2.2：遮掉部分格子的牌面（見 recog）最多到這個距離仍可算確定 */
    const val PARTIAL_SURE_D = 22f
    /** 超過這個距離就不像任何已知牌（新牌面、或兩張牌疊在一起的錯誤裁切） */
    const val NONE_D = 30f
    /** 線上種類：新樣本與原型的距離 */
    private const val ONLINE_JOIN = 8f
    private const val ONLINE_MAX_SAMPLES = 6
    const val ONLINE_BASE = 100
    /** 線上種類上限（長時間執行保護；每關重設） */
    const val MAX_ONLINE = 40

    private const val CW = Face.W / 2
    private const val CH = Face.H / 2

    enum class Conf { SURE, WEAK, NONE }

    class Recog(
        val cls: Int, val d1: Float, val second: Int, val d2: Float, val conf: Conf,
        /** 最接近的幾個種類與距離（含 cls 本身，已套用別名），給「最後手段」判斷可能性用 */
        val top: List<Pair<Int, Float>> = emptyList()
    ) {
        val sure: Boolean get() = conf == Conf.SURE
        /** 到種類 [c] 的距離；不在前幾名時回傳無限大 */
        fun distTo(c: Int): Float = top.firstOrNull { it.first == c }?.second ?: Float.MAX_VALUE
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
    /**
     * v2.5 D：遊戲確認過的線上種類（兩張一起被消掉、或確認是某個已知種類的別名）。
     * 沒確認的線上種類只在這一關用（換關時 [dropUnverified] 丟掉）、不存檔：誤建的種類（裁錯的牌面、特效）不會污染之後的關卡。
     */
    private val verified = HashSet<Int>()

    fun name(cls: Int): String = when {
        cls < 0 -> "?"
        cls >= IqBadge.VARIANT_BASE -> name(cls - IqBadge.VARIANT_BASE) + "+IQ"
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
    fun resetOnline() { online.clear(); onlineProto.clear(); alias.clear(); verified.clear(); nextOnline = ONLINE_BASE; onlineDirty = true }

    /** v2.5：線上種類 [cls] 被遊戲確認（兩張一起消掉）。回傳 true = 這次才確認。 */
    @Synchronized
    fun markVerified(cls: Int): Boolean {
        val c = canonical(cls)
        if (c < ONLINE_BASE || c !in onlineProto) return false
        val added = verified.add(c)
        if (added) onlineDirty = true
        return added
    }

    fun isVerified(cls: Int): Boolean = canonical(cls).let { it < ONLINE_BASE || it in verified }
    val unverifiedClasses: Int get() = onlineProto.keys.count { it !in verified && alias[it] == null }

    /** v2.5：換關時丟掉沒被確認的線上種類（別名指向的、或被別名指到的不丟）。回傳丟掉的數量。 */
    @Synchronized
    fun dropUnverified(): Int {
        val victims = onlineProto.keys.filter { id -> id !in verified && alias[id] == null && alias.values.none { it == id } }
        for (v in victims) { onlineProto.remove(v); online.removeAll { it.cls == v } }
        if (victims.isNotEmpty()) onlineDirty = true
        return victims.size
    }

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
     *
     * v2.1：先只用內建圖庫判斷；內建圖庫已經「確定」時，線上種類不參與。log 083726 中一張 9 筒因裁切錯誤被
     * 學成線上種類 N0，之後每一張正常的 9 筒都「最接近 N0」，再也配不到托盤裡的 9 筒。
     */
    @Synchronized
    fun classify(f: Face): Recog {
        if (tpls.isEmpty() && online.isEmpty()) return Recog(-1, Float.MAX_VALUE, -1, Float.MAX_VALUE, Conf.NONE)
        if (f.vis != null && f.visibleCells < 0.2f * Face.W * Face.H) return Recog(-1, Float.MAX_VALUE, -1, Float.MAX_VALUE, Conf.NONE)
        val bank = recog(f, rank(f, tpls))
        if (bank.sure || online.isEmpty()) return bank
        return recog(f, rank(f, tpls + online))
    }

    private fun recog(f: Face, r: List<Pair<Int, Float>>): Recog {
        if (r.isEmpty()) return Recog(-1, Float.MAX_VALUE, -1, Float.MAX_VALUE, Conf.NONE)
        val (c1, d1) = r[0]
        val second = r.getOrNull(1)
        val d2 = second?.second ?: Float.MAX_VALUE
        val conf = when {
            d1 <= SURE_D && d2 - d1 >= SURE_MARGIN -> Conf.SURE
            // v2.2：遮掉一部分的牌面（IQ 緞帶、被隔壁高層牌疊到的邊）殘留一點陰影，距離會比完整牌面高一些；
            // 只要明顯比其他所有種類都接近（第二名至少是兩倍、差 16 以上）也算確定。
            // （同一套圖庫裡最像的兩種牌彼此距離 17.5：被弄髒的牌若和兩種都差不多，第二名不會是兩倍，仍是不確定）
            f.vis != null && d1 <= PARTIAL_SURE_D && d2 >= 2f * d1 && d2 - d1 >= 16f -> Conf.SURE
            d1 <= NONE_D -> Conf.WEAK
            else -> Conf.NONE
        }
        return Recog(c1, d1, second?.first ?: -1, d2, conf, r.take(4))
    }

    /** 依距離排序的 (種類, 距離)；種類已套用別名。 */
    private fun rank(f: Face, all: List<Tpl>): List<Pair<Int, Float>> {
        if (all.isEmpty()) return emptyList()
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
        return per.entries.sortedBy { it.value }.map { it.key to it.value }
    }

    /** 建立線上種類（只能用完整、穩定的牌面），回傳新編號。 */
    @Synchronized
    fun addOnline(f: Face): Int {
        require(f.full)
        if (onlineProto.size >= MAX_ONLINE && !evictOnline()) return -1
        val id = nextOnline++
        onlineProto[id] = f.v
        online.add(Tpl(id, f.v))
        onlineDirty = true
        return id
    }

    /**
     * 線上種類滿了（[MAX_ONLINE]）時騰出一格：丟掉「沒有被遊戲確認、樣本最少、最早建立」的那一種，
     * 讓之後出現的新圖案仍然學得到（種類會保留到下次執行，不能讓一次誤建的種類永遠佔位）。
     */
    @Synchronized
    fun evictOnline(): Boolean {
        val free = onlineProto.keys.filter { id -> alias[id] == null && alias.values.none { it == id } }
        // v2.5：先丟沒被遊戲確認的
        val victim = (free.filter { it !in verified }.ifEmpty { free })
            .minWithOrNull(compareBy<Int>({ id -> online.count { it.cls == id } }, { it })) ?: return false
        onlineProto.remove(victim); online.removeAll { it.cls == victim }
        onlineDirty = true
        return true
    }

    /** 線上種類收集互補樣本：只有和「原型」很接近才加入，避免串接。 */
    @Synchronized
    fun rememberOnline(cls: Int, f: Face) {
        val proto = onlineProto[cls] ?: return
        if (!f.full) return
        if (online.count { it.cls == cls } >= ONLINE_MAX_SAMPLES) return
        if (dist(f.v, proto, null) <= ONLINE_JOIN && online.filter { it.cls == cls }.all { dist(f.v, it.v, null) > 2f }) { online.add(Tpl(cls, f.v)); onlineDirty = true }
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
        verified.add(from)
        onlineDirty = true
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

    // ---- v2.1：學到的新牌要保留（使用者 12/04：「圖庫不要寫死，你不知道之後會不會有新的東西」）
    // 內建圖庫（assets/tiles.bin，或使用者放的覆蓋檔）之外，執行中遇到圖庫沒有的新圖案會建立線上種類；
    // 這些種類（原型、補充樣本、遊戲確認的別名）存到 App 的檔案，下次重開、換關、重新啟動都沿用。

    /** 線上種類有沒有尚未存檔的變更 */
    @Volatile var onlineDirty = false

    /**
     * 存學到的種類：MJOL v1 | 牌面尺寸 | 下一個編號 | 種類數 | (編號, 別名的「名稱」或空字串, 樣本數, 樣本…)。
     * 別名存名稱而不是編號：換了圖庫檔（種類編號可能不同）仍對得上；對不上的別名讀檔時丟掉。
     */
    /** v2.6：回傳實際存了幾種 */
    @Synchronized
    fun saveOnline(out: java.io.OutputStream): Int {
        val d = java.io.DataOutputStream(out.buffered())
        d.write("MJOL".toByteArray()); d.writeInt(1); d.writeInt(Face.W); d.writeInt(Face.H)
        d.writeInt(nextOnline)
        // v2.5：只存遊戲確認過的（或有別名的）線上種類
        val ids = onlineProto.keys.filter { it in verified || alias[it] != null || alias.values.any { a -> a == it } }.sorted()
        d.writeInt(ids.size)
        for (id in ids) {
            d.writeInt(id); d.writeUTF(alias[id]?.let { name(it) } ?: "")
            val samples = listOf(onlineProto[id]!!) + online.filter { it.cls == id && it.v !== onlineProto[id] }.map { it.v }
            d.writeInt(samples.size)
            for (v in samples) for (x in v) d.writeByte(x)
        }
        // 內建種類之間不會有別名；線上種類 → 內建種類的別名已隨各種類寫入
        d.flush()
        onlineDirty = false
        return ids.size
    }

    /** 讀回學到的種類（取代目前的線上種類）。回傳種類數；格式不符時不變動並丟出例外。 */
    @Synchronized
    fun loadOnline(ins: java.io.InputStream): Int {
        val d = java.io.DataInputStream(ins.buffered())
        val magic = ByteArray(4); d.readFully(magic)
        require(String(magic) == "MJOL") { "learned: bad magic" }
        require(d.readInt() == 1) { "learned: version" }
        require(d.readInt() == Face.W && d.readInt() == Face.H) { "learned: face size" }
        val next = d.readInt()
        val n = d.readInt()
        val protos = HashMap<Int, IntArray>(); val tps = ArrayList<Tpl>(); val al = HashMap<Int, Int>()
        repeat(n) {
            val id = d.readInt(); val toName = d.readUTF(); val k = d.readInt()
            val to = when {
                toName.isEmpty() -> -1
                toName.startsWith("N") && toName.drop(1).toIntOrNull() != null -> ONLINE_BASE + toName.drop(1).toInt()
                else -> names.indexOf(toName)
            }
            repeat(k) { j ->
                val v = IntArray(Face.W * Face.H * 3) { d.readUnsignedByte() }
                if (j == 0) protos[id] = v
                tps.add(Tpl(id, v))
            }
            if (to >= 0) al[id] = to
        }
        online.clear(); onlineProto.clear(); alias.clear(); verified.clear()
        online.addAll(tps); onlineProto.putAll(protos); alias.putAll(al)
        verified.addAll(protos.keys)          // 存過檔的都是確認過的（v2.4 以前存的也一律視為確認）
        nextOnline = maxOf(next, (protos.keys.maxOrNull() ?: (ONLINE_BASE - 1)) + 1)
        onlineDirty = false
        return protos.size
    }
}
