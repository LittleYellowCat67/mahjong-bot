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
    val tray: List<TileBank.Recog>
) {
    val n: Int get() = a.tiles.size
}

object Recognizer {
    private class Cached(val l: Int, val t: Int, val full: Boolean, val v: IntArray, val r: TileBank.Recog)
    private var cache = ArrayList<Cached>()
    private class Pend(val l: Int, val t: Int, val f: Face)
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
        for ((i, t) in a.tiles.withIndex()) {
            val f = t.face ?: continue
            if (t.covered && t.coverUnknown) continue          // 壓在上面的牌看不到：看得到的範圍不可靠
            var r = lookup(t.l, t.t, f, next)
            if (!t.covered && f.full && f.measured && r.conf == TileBank.Conf.NONE && TileBank.loaded) {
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
        val tray = a.tray.map { s -> lookup(1000 + s.index, 0, s.face, next) }
        cache = next; pending = pendNext
        return RecFrame(a, rec, type, guessed, tray)
    }
}
