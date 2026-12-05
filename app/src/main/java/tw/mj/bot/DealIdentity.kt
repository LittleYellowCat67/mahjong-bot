package tw.mj.bot

import kotlin.math.abs

/**
 * v2.5 A. 牌局身分判定：這一次開局和上一次是不是「同一副牌」。
 *
 * 只有確定是同一副牌，上一次「走哪一步會死」才適用；只是版面（位置、疊法）相同、牌種重新洗過時，
 * 只能沿用幾何與遮擋關係（[LayoutMemory]），絕不能拿上一次的失敗路徑來剪掉這一次的候選。
 *
 * 實測（log 20261205_185212，Lv.6 五次開局）：位置 100% 相同，但同一格的牌每次都不同（只有 4 張企鵝圖片牌固定），
 * 比對得到的一致率約 10~20% → [DealMatch.SAME_GEOMETRY_ONLY]。所以在這款遊戲裡，重開＝同版面、新牌局。
 *
 * 判定（保守：寧可判成不同，也不誤判成同一副）：
 *  - 螢幕尺寸、托盤容量、App 版本、牌的大小（±4%）有任何不同 → [DealMatch.NEW_OR_UNCERTAIN]
 *  - 開局位置（±[POS_TOL] px）對得上的比例 < [GEO_MIN] → [DealMatch.NEW_OR_UNCERTAIN]
 *  - 位置相同時，比較兩邊都認得的牌：至少 [MIN_COMPARED] 張、一致率 ≥ [SAME_AGREE]、可信度 ≥ [SAME_CONF] → [DealMatch.SAME_DEAL]
 *  - 其餘（牌不同、或可比較的牌太少）→ [DealMatch.SAME_GEOMETRY_ONLY]
 * 純 Kotlin，可在 JVM 測試。
 */
enum class DealMatch { SAME_DEAL, SAME_GEOMETRY_ONLY, NEW_OR_UNCERTAIN }

class DealFingerprint(
    val w: Int, val h: Int, val trayCap: Int, val app: String, val unit: Float,
    /** 開局每張牌的左上角與牌種（canonical；-1 = 不確定） */
    val l: IntArray, val t: IntArray, val face: IntArray
) {
    val size: Int get() = l.size

    /** 開局認得（牌種確定）的張數 */
    val known: Int get() = face.count { it >= 0 }
}

object DealIdentity {
    const val POS_TOL = 6
    const val GEO_MIN = 0.90f
    const val MIN_COMPARED = 8
    const val SAME_AGREE = 0.95f
    const val SAME_CONF = 0.90f

    class Verdict(
        val match: DealMatch,
        /** 對這個判定的信心（0~1） */
        val confidence: Float,
        /** 位置對得上的比例 */
        val geo: Float,
        /** 兩邊都認得、可以比較的牌數與一致的張數 */
        val compared: Int, val agree: Int,
        val note: String
    ) {
        override fun toString() = "$match（信心 %.2f；位置 %.0f%%，牌種 $agree/$compared 一致）$note".format(confidence, geo * 100)
    }

    fun of(a: Analysis, rf: RecFrame, app: String = BuildInfo.VERSION): DealFingerprint {
        val n = a.tiles.size
        return DealFingerprint(a.w, a.h, a.trayCap, app, a.unit,
            IntArray(n) { a.tiles[it].l }, IntArray(n) { a.tiles[it].t }, IntArray(n) { if (it < rf.type.size) rf.type[it] else -1 })
    }

    fun compare(prev: DealFingerprint?, cur: DealFingerprint): Verdict {
        if (prev == null) return Verdict(DealMatch.NEW_OR_UNCERTAIN, 1f, 0f, 0, 0, "：第一次看到這個盤面")
        if (prev.w != cur.w || prev.h != cur.h || prev.trayCap != cur.trayCap || prev.app != cur.app ||
            abs(prev.unit - cur.unit) > 0.04f * prev.unit)
            return Verdict(DealMatch.NEW_OR_UNCERTAIN, 1f, 0f, 0, 0, "：畫面、托盤容量、版本或牌的大小不同")
        // 位置一一對應（每張最多配一次）
        val used = BooleanArray(prev.size)
        val pairOf = IntArray(cur.size) { -1 }
        for (i in 0 until cur.size) {
            var best = -1; var bd = Int.MAX_VALUE
            for (j in 0 until prev.size) {
                if (used[j]) continue
                val d = abs(prev.l[j] - cur.l[i]) + abs(prev.t[j] - cur.t[i])
                if (abs(prev.l[j] - cur.l[i]) <= POS_TOL && abs(prev.t[j] - cur.t[i]) <= POS_TOL && d < bd) { bd = d; best = j }
            }
            if (best >= 0) { used[best] = true; pairOf[i] = best }
        }
        val matched = pairOf.count { it >= 0 }
        val geo = if (maxOf(prev.size, cur.size) == 0) 0f else matched.toFloat() / maxOf(prev.size, cur.size)
        if (cur.size < 6 || geo < GEO_MIN)
            return Verdict(DealMatch.NEW_OR_UNCERTAIN, 1f - geo, geo, 0, 0, "：開局位置不同（換關，或不是開局畫面）")
        var compared = 0; var agree = 0
        for (i in 0 until cur.size) {
            val j = pairOf[i]
            if (j < 0 || cur.face[i] < 0 || prev.face[j] < 0) continue
            compared++
            if (TileBank.canonical(cur.face[i]) == TileBank.canonical(prev.face[j])) agree++
        }
        val rate = if (compared == 0) 0f else agree.toFloat() / compared
        // 可比較的牌越多越可信；8 張以下不下「同一副」的結論
        val conf = rate * minOf(1f, compared / 16f) * geo
        return when {
            compared >= MIN_COMPARED && rate >= SAME_AGREE && conf >= SAME_CONF ->
                Verdict(DealMatch.SAME_DEAL, conf, geo, compared, agree, "：位置與牌種都相同")
            compared >= MIN_COMPARED && rate < 0.8f ->
                Verdict(DealMatch.SAME_GEOMETRY_ONLY, minOf(1f, (1f - rate) * minOf(1f, compared / 16f) + 0.2f).coerceAtMost(1f), geo, compared, agree,
                    "：同版面、牌種重新洗過（失敗路徑不適用）")
            else -> Verdict(DealMatch.SAME_GEOMETRY_ONLY, 0.5f, geo, compared, agree, "：同版面，但可比較的牌不足以確認是同一副（不剪枝）")
        }
    }
}
