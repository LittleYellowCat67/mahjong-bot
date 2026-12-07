package tw.mj.bot

import kotlin.math.abs

/**
 * 每一幀：盤面每張牌、托盤每一格 → 遊戲牌種＋可信度。
 *
 * - 完整牌面（可點、或只被左右夾住的牌）：[TileBank.classify]，SURE 才算已知。
 * - 被壓住的牌：只比看得到的格子（約 40% 牌面）；同樣要 SURE 才拿來做前瞻規劃（「猜」），絕不直接點。
 * - 結果依位置快取：盤面在兩次點擊之間大多不變，只有牌面真的變了的位置才重新比對（手機上省 CPU）。
 * - 圖庫完全沒有的新圖案（NONE）：同一位置連續兩幀看到幾乎相同的完整牌面，才建立線上種類。
 */
class RecFrame(
    val a: Analysis,
    /** 每張牌的辨識結果（null = 沒有牌面可比） */
    val rec: Array<TileBank.Recog?>,
    /** 規劃用的牌種：SURE 的種類（已套用別名），否則 -1 */
    val type: IntArray,
    /** 被壓住、由部分牌面猜出來的 */
    val guessed: BooleanArray,
    /** 托盤每一格的辨識 */
    val tray: List<TileBank.Recog>,
    /** v2.7：記憶牌背面（[MemoryTiles.isBack]）：不辨識、不聚類，type 由 [MemoryTiles] 依記住的圖案填入 */
    val memBack: BooleanArray = BooleanArray(a.tiles.size)
) {
    val n: Int get() = a.tiles.size
}

object Recognizer {
    private class Cached(val l: Int, val t: Int, val full: Boolean, val v: IntArray, val r: TileBank.Recog)
    private var cache = ArrayList<Cached>()
    private class Pend(val l: Int, val t: Int, val f: Face)

    /** v2.2 兩張圖庫認不得的完整牌面，距離 ≤ 這個值就當成同一種（見 recognize 的說明） */
    const val PAIR_SAME = 16f
    /** 同一群裡任兩張的距離上限 */
    const val PAIR_MAX = 18f
    /** v2.2 圖片牌（量不到邊的牌面）單獨出現時，和圖庫最接近的一種距離要超過這個值才建立新種類（實測圖片牌 52~61） */
    const val NEW_PICTURE_D = 45f
    private var pending = ArrayList<Pend>()

    var classified = 0; private set
    var reused = 0; private set

    @Synchronized
    fun reset() { cache = ArrayList(); pending = ArrayList() }

    /** 不移位的快速距離，用來判斷同一位置的牌面有沒有變（陰影變化、牌被拿走、特效）。 */
    private fun same(a: IntArray, b: IntArray): Boolean {
        var s = 0L
        var i = 0
        while (i < a.size) { s += abs(a[i] - b[i]); i += 3 }   // 只看 R，足以分辨換了牌
        return s.toFloat() / (a.size / 3) < 4f
    }

    private fun lookup(l: Int, t: Int, f: Face, next: ArrayList<Cached>): TileBank.Recog {
        val hit = cache.firstOrNull { abs(it.l - l) <= 2 && abs(it.t - t) <= 2 && it.full == f.full && same(it.v, f.v) }
        val r = if (hit != null) { reused++; hit.r } else { classified++; TileBank.classify(f) }
        next.add(Cached(l, t, f.full, f.v, r))
        return r
    }

    @Synchronized
    fun recognize(a: Analysis): RecFrame {
        val n = a.tiles.size
        val rec = arrayOfNulls<TileBank.Recog>(n)
        val type = IntArray(n) { -1 }
        val guessed = BooleanArray(n)
        val next = ArrayList<Cached>()
        val pendNext = ArrayList<Pend>()
        val memBack = BooleanArray(n)
        for ((i, t) in a.tiles.withIndex()) {
            val f = t.face ?: continue
            // v2.7：記憶牌背面每張都一樣：不比對圖庫、不建立線上種類、不和別張「看起來一樣」配成一對
            if (MemoryTiles.isBack(f)) { memBack[i] = true; continue }
            if (t.covered && t.coverUnknown) continue          // 壓在上面的牌看不到：看得到的範圍不可靠
            var r = lookup(t.l, t.t, f, next)
            // v2.2：圖片牌沒有米白色牌面、量不到邊（measured = false），只要和圖庫每一種都差很多（> [NEW_PICTURE_D]）也可以建立
            // v2.11（12/07 log 093130：學到的 36 種線上種類大多是兩張牌拼起來的錯誤裁切，例如 (405,573)、(553,586)、
            // (417,1052) 都是格點補出來的位置；這些假種類又把真的牌搶走 → 可點的牌認不得、不點）：
            // 格點補出來的牌（位置是推算的）不拿來建立新種類，只拿來比對。
            if (!t.covered && !t.inferred && !t.seam && f.full && (f.measured || r.d1 > NEW_PICTURE_D) && r.conf == TileBank.Conf.NONE && TileBank.loaded) {
                // 新圖案：同位置上一幀也看過幾乎一樣、而且邊線量測正常的完整牌面 → 建立線上種類
                // （v2.1：只用量測到的牌面；依幾何推算的牌面可能框錯，不能拿來當新種類的原型）
                val p = pending.firstOrNull { abs(it.l - t.l) <= 3 && abs(it.t - t.t) <= 3 && TileBank.dist(it.f.v, f.v, null) <= 6f }
                if (p != null) {
                    val id = TileBank.addOnline(f)
                    if (id >= 0) {
                        Trace.log("  新牌面（圖庫沒有）：(${t.l},${t.t}) 建立線上種類 ${TileBank.name(id)}，最接近 ${TileBank.name(r.cls)}/%.0f".format(r.d1))
                        r = TileBank.Recog(id, 0f, r.cls, r.d1, TileBank.Conf.SURE, listOf(id to 0f) + r.top)
                        next[next.size - 1] = Cached(t.l, t.t, true, f.v, r)
                    }
                } else pendNext.add(Pend(t.l, t.t, f))
            }
            if (r.sure && r.cls >= TileBank.ONLINE_BASE && f.full) TileBank.rememberOnline(r.cls, f)
            rec[i] = r
            if (r.sure) { type[i] = TileBank.canonical(r.cls); guessed[i] = t.covered }
        }
        // ---- v2.2 像人一樣比對：圖庫認不得的牌，盤面上兩張看起來一樣，就是同一種（遊戲裡同種 = 圖案相同）。
        // 不需要事先認識這個圖案：活動關卡的圖片牌（涼亭、杯子蛋糕、紫丁香…）第一次出現就能配對。
        // 門檻 [PAIR_SAME]：標註資料（600 幀、同一幀內完整牌面兩兩比較）同種 91.6% ≤ 14；不同種 19,210 對最小 17.5。
        if (TileBank.loaded) {
            // v2.2：遮掉 IQ 緞帶、或邊上被上層牌稍微疊到的可點牌（牌面 ≥ 6 成看得到）也算，比較時只比兩張都看得到的格子
            val unk = a.tiles.indices.filter { i -> val t = a.tiles[i]; val f = t.face
                // v2.11：格點補出來的牌可以（沒有米白邊的圖片牌常常只靠格點找到，例如杯子蛋糕），但牌面中間有別張牌的上緣
                // 橫過（接縫，見 Tile.seam）的不算：那是兩張牌拼起來的裁切，對稱的盤面上兩個位置會切出一樣的假牌面
                f != null && !memBack[i] && !t.covered && !(t.inferred && t.seam) && f.visibleCells >= 0.6f * Face.W * Face.H && rec[i]?.sure != true }
            fun dm(x: Int, y: Int): Float { val fx = a.tiles[x].face!!; val fy = a.tiles[y].face!!
                return TileBank.dist(fx.v, fy.v, Face.bothVisible(fx, fy)) }
            if (unk.size >= 2) {
                val parent = IntArray(unk.size) { it }
                fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
                for (p in unk.indices) for (q in p + 1 until unk.size) {
                    if (dm(unk[p], unk[q]) <= PAIR_SAME) parent[find(p)] = find(q)
                }
                for (g in unk.indices.groupBy { find(it) }.values) {
                    if (g.size < 2) continue
                    val members = g.map { unk[it] }
                    // 群組裡任何兩張都要夠像（避免一串「有點像」連成一群）
                    if (members.any { x -> members.any { y -> x < y && dm(x, y) > PAIR_MAX } }) continue
                    // 新種類的原型要用完整牌面（遮掉的格子裡是緞帶或別張牌）
                    // v2.8（使用者 12/06 截圖：收尾剩兩張衣櫃圖片牌，兩張的牌面都被「右側有疊上來的牌」的判斷遮掉一條
                    // ——其實是衣櫃本身的直線——沒有完整牌面 → 不建立種類 → 規劃器一直重新辨識）：沒有完整牌面時，
                    // 用看得到最多（≥ 8 成）的那一張當原型。線上種類只在這一關暫用，遊戲確認（兩張一起消掉）前不存檔。
                    val f0 = members.map { a.tiles[it].face!! }.let { fs -> fs.firstOrNull { it.full }
                        ?: fs.filter { it.visibleCells >= 0.8f * Face.W * Face.H }.maxByOrNull { it.visibleCells } } ?: continue
                    // 已經學過這個圖案（線上種類）就沿用，不重複建立
                    val known = TileBank.classify(f0).takeIf { it.cls >= TileBank.ONLINE_BASE && it.d1 <= PAIR_SAME }
                    val id = known?.cls ?: TileBank.addOnline(if (f0.full) f0 else Face(f0.v, null))
                    if (id < 0) continue
                    if (known == null) Trace.log("  看起來一樣的新牌：${members.joinToString(" ") { "(${a.tiles[it].l},${a.tiles[it].t})" }} → 新種類 ${TileBank.name(id)}")
                    for (m in members) {
                        val rr = TileBank.Recog(id, 0f, rec[m]?.cls ?: -1, rec[m]?.d1 ?: 99f, TileBank.Conf.SURE, listOf(id to 0f) + (rec[m]?.top ?: emptyList()))
                        rec[m] = rr; type[m] = TileBank.canonical(id)
                        val t = a.tiles[m]
                        val k = next.indexOfFirst { it.l == t.l && it.t == t.t }
                        if (k >= 0) next[k] = Cached(t.l, t.t, t.face!!.full, t.face!!.v, rr)
                    }
                }
            }
        }
        // v2.2：IQ 加分牌經遊戲測試「不能」和一般牌消去時，當成另一種（只和加分牌配）
        if (IqBadge.same == false) for (i in 0 until n) if (a.tiles[i].badge) type[i] = IqBadge.variant(type[i])
        val tray = a.tray.map { s -> lookup(1000 + s.index, 0, s.face, next) }
        cache = next; pending = pendNext
        return RecFrame(a, rec, type, guessed, tray, memBack)
    }
}
