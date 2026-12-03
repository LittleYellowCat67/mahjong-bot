package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 牌面辨識的回歸測試。
 *
 * 外觀相似、遊戲上不同：下列每一組都曾被 v1.5 合併成同一種，bot 以為能配、實際塞滿托盤。
 * 畫面上這兩張牌在托盤中並排（遊戲沒有消除）＝遊戲規則證明它們不是同一種。
 */
class RecognitionRegressionTest {
    private fun tray(name: String): List<TileBank.Recog> = Fixtures.run(name).rf.tray

    private fun assertTraySure(name: String, vararg expect: String) {
        val t = tray(name)
        assertEquals("$name tray size", expect.size, t.size)
        for ((i, e) in expect.withIndex()) {
            assertEquals("$name slot $i", e, TileBank.name(t[i].cls))
            assertTrue("$name slot $i must be SURE: ${t[i]}", t[i].sure)
        }
    }

    @Test fun blueOrchidIsNotBlueIris() = assertTraySure("184916_00041", "F_orchid", "F_iris")
    @Test fun sunflowerBunchIsNotCalla() = assertTraySure("184916_00029", "F_sunbunch", "F_calla")
    @Test fun lilyIsNotSunflowerBunch() = assertTraySure("184916_00044", "F_orchid", "F_lily", "F_sunbunch")
    @Test fun fourDotsIsNotTwoWan() = assertTraySure("190327_00013", "D4", "W2")

    @Test fun threeDotsIsNotFiveDots() {
        val t = tray("190327_00005")
        assertEquals("D3", TileBank.name(t[0].cls)); assertTrue(t[0].sure)
        assertNotEquals("the 5-dot in the tray must never be read as 3-dot", "D3", TileBank.name(t[1].cls))
    }

    /** 白板在托盤中的縮圖：v2.0 初版缺少托盤樣本而一律判為不確定。 */
    @Test fun whiteDragonInTray() {
        assertTraySure("120654_00035", "DW")
        assertEquals("DW", TileBank.name(tray("174644_00407")[1].cls))
        assertEquals("DW", TileBank.name(tray("114858_00064")[2].cls))
    }

    /** log 184916 #58：托盤是 5 筒；盤面左側 (34,597) 才是 5 筒，(63,951) 的是 4 筒（v1.5 兩者同為 #28）。 */
    @Test fun fourDotsAndFiveDotsOnTheBoardStayApart() {
        val r = Fixtures.run("184916_00058")
        val five = Fixtures.tileAt(r.a, 34, 597)
        val four = Fixtures.tileAt(r.a, 63, 951)
        assertEquals("D5", TileBank.name(r.rf.type[five]))
        assertEquals("D4", TileBank.name(r.rf.type[four]))
    }

    /** 同一張牌在盤面（大）與托盤（小、可能有綠框）要辨識成同一種。 */
    @Test fun sameTileOnBoardAndInTrayIsOneType() {
        val r = Fixtures.run("114858_00034")
        val tulip = Fixtures.tileAt(r.a, 87, 820)
        assertEquals("F_tulip", TileBank.name(r.rf.type[tulip]))
        assertEquals("F_tulip", TileBank.name(r.rf.tray[2].cls))
    }
}
