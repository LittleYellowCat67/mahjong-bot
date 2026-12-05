package tw.mj.bot

/**
 * v2.2「IQ+N」加分牌（牌面右上角藍色緞帶）。
 *
 * 預設把它當成同一種牌（緞帶遮掉後辨識），但這是假設，所以 bot 會**自動測試**：第一次拿加分牌和一般的同種牌配對時，
 * 看遊戲有沒有把兩張消掉，結果記在設定裡（之後不再測）。
 *  - 消掉了 → [same] = true（確認可以配）。
 *  - 沒消掉（托盤反而多一張）→ [same] = false：之後加分牌當成另一種（只和加分牌配），辨識成 [variant] 的編號。
 */
object IqBadge {
    /** null = 還沒測過；true = 遊戲確認可以和一般同種牌消去；false = 不行。 */
    @Volatile var same: Boolean? = null
    const val PREF_KEY = "iqBadgeSame"      // 0 = 未測、1 = 可以、2 = 不行
    const val VARIANT_BASE = 10_000

    fun variant(type: Int): Int = if (type < 0 || type >= VARIANT_BASE) type else VARIANT_BASE + type
    fun base(type: Int): Int = if (type >= VARIANT_BASE) type - VARIANT_BASE else type
    fun isVariant(type: Int): Boolean = type >= VARIANT_BASE

    fun fromPref(v: Int) { same = when (v) { 1 -> true; 2 -> false; else -> null } }
    fun toPref(): Int = when (same) { true -> 1; false -> 2; null -> 0 }

    fun describe(): String = when (same) {
        null -> "還沒測過（第一次遇到會自動測試）"
        true -> "已測試：可以和一般的同種牌消去"
        false -> "已測試：不能和一般牌消去（加分牌只和加分牌配）"
    }
}
