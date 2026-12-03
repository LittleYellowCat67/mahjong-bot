package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 偵測（Vision）的回歸測試：每個案例都來自實機 log 中造成錯誤判斷的畫面。 */
class VisionRegressionTest {

    /**
     * log 174644 #424：右上 (552,281) 的牌被上層 (540,347) 壓住。上層牌的上緣疊在下層牌面上，
     * 邊線是灰色陰影而不是深色描邊，v1.x 完全偵測不到它 → 把 (552,281) 當成可點、牌面混入兩張牌。
     */
    @Test fun upperTileOnTopOfAnotherFaceIsDetected() {
        Fixtures.bank()
        val a = Vision.analyze(Fixtures.img("174644_00424"))
        val under = Fixtures.tileAt(a, 552, 281)
        val upper = Fixtures.tileAt(a, 540, 347)
        assertTrue("(552,281) must be covered", a.tiles[under].covered)
        assertTrue("covered by the detected upper tile", upper in a.tiles[under].coverers)
        assertTrue("the upper tile itself is free", a.tiles[upper].free)
    }

    /** log 103744 #1：遊戲「提示」的螢光綠外框取代了上層牌的邊線；仍要知道 (552,281) 被壓住。 */
    @Test fun hintGlowEdgeStillCovers() {
        Fixtures.bank()
        val a = Vision.analyze(Fixtures.img("103744_00001"))
        assertTrue(a.tiles[Fixtures.tileAt(a, 552, 281)].covered)
    }

    /**
     * log 113614 #66：(87,820) 的菊花左右兩側露出的是「下層」的牌，不會擋住它；遊戲接受了這次點擊。
     * v1.x 的像素取樣把它判成被夾住（實機點擊結果中約 4% 可點的牌被這樣誤判）。
     */
    @Test fun lowerLayerTilesBesideATileDoNotSideLockIt() {
        Fixtures.bank()
        val a = Vision.analyze(Fixtures.img("113614_00066"))
        val t = a.tiles[Fixtures.tileAt(a, 87, 820)]
        assertFalse(t.sideLocked)
        assertTrue(t.free)
    }

    /** log 184916 #59：Out of space 彈窗的 4 張縮小示意牌不是盤面。 */
    @Test fun outOfSpacePopupIsRecognised() {
        val a = Vision.analyze(Fixtures.img("184916_00059"))
        assertTrue(a.looksLikeOutOfSpace)
    }

    /** 牌面幾何常數：完整牌面的米白色範圍與 (l,t)+unit 推算的範圍一致（被壓住的牌只能用幾何方式定位）。 */
    @Test fun faceGeometryMatchesMeasuredFaces() {
        Fixtures.bank()
        var n = 0
        for (name in listOf("114858_00034", "120654_00117", "182846_00212")) {
            val a = Vision.analyze(Fixtures.img(name))
            for (t in a.tiles) {
                val f = t.face ?: continue
                if (!f.full || t.covered) continue
                val gx = t.l + (Vision.FACE_X0 * a.unit).toInt(); val gy = t.t + (Vision.FACE_Y0 * a.unit).toInt()
                assertTrue("x0 ${f.x0} vs $gx", kotlin.math.abs(f.x0 - gx) <= 3)
                assertTrue("y0 ${f.y0} vs $gy", kotlin.math.abs(f.y0 - gy) <= 3)
                n++
            }
        }
        assertTrue(n > 10)
        assertEquals(24, Face.W); assertEquals(30, Face.H)
    }
}
