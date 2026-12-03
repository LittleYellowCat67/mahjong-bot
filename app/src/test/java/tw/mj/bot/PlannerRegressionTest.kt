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
    private fun assertMatch(name: String, type: String, l: Int, t: Int) {
        val p = Fixtures.run(name).plan
        assertEquals("$name: ${p.why}\n${p.detail}", Status.MATCH, p.status)
        assertEquals(type, TileBank.name(p.type))
        assertNotNull(p.tile)
        val tile = p.tile!!
        assertTrue("$name tapped $tile", kotlin.math.abs(tile.l - l) <= 4 && kotlin.math.abs(tile.t - t) <= 4)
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
    @Test fun genuineDeadBoard() {
        for (name in listOf("113614_00092", "184916_00044")) {
            val p = Fixtures.run(name).plan
            assertEquals("$name: ${p.why}", Status.NO_SAFE_MOVE, p.status)
            assertEquals(3, p.tray.size)
        }
    }
}
