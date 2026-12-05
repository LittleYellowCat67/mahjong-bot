package tw.mj.bot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.2 立體格點：牌在半欄、半列的格點上，每高一層畫面往左上偏 (−0.091×欄距, −0.086×列距)。
 * 以花牌關的實測值（欄距 129.5、列距 158 px）檢查常見位移的分解，以及用它判斷「壓住」「夾住」。
 */
class LatticeTest {
    private val lat = Lattice(129.5f / 2, 158f / 2, -0.091f * 129.5f, -0.086f * 158f, 8.4f)
    private fun at(l: Int, t: Int) = Tile(l, t, l + 125, t + 148)

    @Test fun commonOffsetsDecompose() {
        val a = at(300, 600)
        // 樓梯：往下半列、高 1 層 → 壓住
        assertArrayEquals(intArrayOf(0, 1, 1), lat.rel(a, at(288, 665)))
        // 隔一階：下一列、高 2 層 → 不重疊
        assertArrayEquals(intArrayOf(0, 2, 2), lat.rel(a, at(277, 731)))
        // 083726 #676：菊花右邊的鳶尾 (+94,+40) = 右一欄、下半列、高 3 層
        assertArrayEquals(intArrayOf(2, 1, 3), lat.rel(a, at(394, 640)))
        // (−118,+92) = 左一欄、下半列、低 1 層
        assertArrayEquals(intArrayOf(-2, 1, -1), lat.rel(a, at(182, 692)))
        // 同一層右邊一欄
        assertArrayEquals(intArrayOf(2, 0, 0), lat.rel(a, at(430, 600)))
        // 對不上格點的位移（例如假偵測）
        assertNull(lat.rel(a, at(340, 630)))
    }

    @Test fun chrysanthemumNotCoveredByHigherNeighbour() {
        val r = Fixtures.run("083726_00676")
        val i = Fixtures.tileAt(r.a, 164, 596)
        val t = r.a.tiles[i]
        assertFalse("菊花不應被判成被壓住：被 ${t.coverers.map { r.a.tiles[it] }} 壓", t.covered)
        assertTrue(t.free)
    }

    /** 083726 #720：(152,978) 實機點擊成功；左上方的 (34,913) 比它低一層，不可能藏住左邊的鄰牌。 */
    @Test fun lowerTileDoesNotHideNeighbour() {
        val r = Fixtures.run("083726_00720")
        val t = r.a.tiles[Fixtures.tileAt(r.a, 152, 978)]
        assertTrue("L=${t.leftN} R=${t.rightN} covered=${t.covered}", t.free)
    }

    /** 活動關（功夫熊貓）#991：(420,987) 實機點擊成功；欄距 125、列距 152，同一套格點規則。 */
    @Test fun eventLevelTappedTileIsFree() {
        val r = Fixtures.run("172534_000991")
        val t = r.a.tiles[Fixtures.tileAt(r.a, 420, 987)]
        assertTrue("L=${t.leftN} R=${t.rightN} covered=${t.covered}", t.free)
    }

    /**
     * 111650 #74：五筒 (423,438) 右邊的六筒同一層（上半被高一層的四條蓋住，下半看得到紅、黑圓）；
     * 左邊同一格被更高的樓梯牌擋住、看不到 → 兩邊都算夾住。v2.1 只認米白色，把彩色牌面當成空位，判成可點。
     */
    @Test fun colourfulNeighbourStillBlocks() {
        val r = Fixtures.run("111650_00074")
        val t = r.a.tiles[Fixtures.tileAt(r.a, 423, 438)]
        assertFalse(t.covered)
        assertTrue("右邊有同一層的六筒", t.rightN)
        assertTrue(t.sideLocked)
    }

    /**
     * 174644 #395：浮在上面的六條 (476,583) 實機點擊成功。右邊白板的紅色內框被偵測成一張「牌」，
     * 它和附近每一張牌都對不上格點（真的牌一定在格點上）→ 不拿來判斷夾住；左邊那張是高 5 層還是低 1 層的混淆，
     * 用整個畫面推出的層數解決。
     */
    @Test fun offLatticeDetectionDoesNotBlock() {
        val r = Fixtures.run("174644_00395")
        val t = r.a.tiles[Fixtures.tileAt(r.a, 476, 583)]
        assertTrue("L=${t.leftN} R=${t.rightN} covered=${t.covered}", t.free)
    }

    @Test fun estimateMeasuresPitchFromFrame() {
        val r = Fixtures.run("172534_000991")
        val l = Lattice.estimate(r.a.tiles, r.a.unit)
        assertEquals(125.5f, 2 * l.hc, 2.5f)
        assertEquals(152.5f, 2 * l.hr, 2.5f)
    }
}
