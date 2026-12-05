package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「錯誤死局」回歸：下列畫面在 v1.x 連續 3 次判為「沒有不會塞滿托盤的步」而重開，
 * 但托盤裡的牌在盤面上有一張完全露出、可點的同種牌。
 */
class PlannerRegressionTest {
    /**
     * 必須配托盤，而且指定位置的那張牌要被正確辨識、可點、是候選的配對步。
     * v2.1：同分的配對步不只一個時（例如 120654 #131 托盤三張都能配），選哪一個由評估決定，
     * 所以只要求「選的是配托盤」且指定的牌辨識正確並列為配對候選，不再要求同分時一定選它。
     */
    private fun assertMatch(name: String, type: String, l: Int, t: Int) {
        val r = Fixtures.run(name)
        val p = r.plan
        assertEquals("$name: ${p.why}\n${p.detail}", Status.MATCH, p.status)
        assertNotNull(p.tile)
        assertTrue("$name: 選的牌必須可點", p.tile!!.free)
        val i = Fixtures.tileAt(r.a, l, t)
        assertEquals("$name ($l,$t) 的辨識", type, TileBank.name(r.rf.type[i]))
        assertTrue("$name ($l,$t) 可點", r.a.tiles[i].free)
        assertTrue("$name ($l,$t) 是配托盤的候選：${p.detail}", p.detail.contains("(${r.a.tiles[i].l},${r.a.tiles[i].t})${type}配"))
    }

    @Test fun tulip() = assertMatch("114858_00034", "F_tulip", 87, 820)
    @Test fun rose() = assertMatch("120654_00117", "F_rose", 88, 820)
    @Test fun orchid() = assertMatch("120654_00131", "F_orchid", 87, 821)
    @Test fun sixDots() = assertMatch("182846_00134", "D6", 87, 820)
    @Test fun iris() = assertMatch("182846_00212", "F_iris", 88, 820)
    @Test fun chrysanthemumBesideLowerLayerTiles() = assertMatch("113614_00066", "F_chrys", 87, 820)

    /** log 184916 #58：v1.5 點了 4 筒（以為是 5 筒）而輸掉；正確答案是左側的 5 筒。 */
    @Test fun realFiveDotInsteadOfFourDot() = assertMatch("184916_00058", "D5", 34, 597)

    /** 真正的死局：托盤 3 張單牌，所有可點的牌都確定辨識且都不同種。 */
    /**
     * v2.2：偵測修正後，184916 #44 多看到一張被陰影／重疊弄髒、辨識不確定的可點牌（7 條，距離 20），
     * 規劃器會先重新辨識幾次（RECHECK）。重新辨識的次數用完之後，仍必須判定為死局（這張不像托盤裡任何一種）。
     */
    @Test fun genuineDeadBoard() {
        for (name in listOf("113614_00092", "184916_00044")) {
            val r = Fixtures.run(name)
            val p = Planner.plan(r.rf, emptyList(), null, Planner.RECHECKS_BEFORE_PROBE + 2)
            assertEquals("$name: ${p.why}", Status.NO_SAFE_MOVE, p.status)
            assertEquals(3, p.tray.size)
        }
    }
}
