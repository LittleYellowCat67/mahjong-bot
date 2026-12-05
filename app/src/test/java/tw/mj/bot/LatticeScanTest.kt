package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * v2.3 格點掃描（LatticeScan）：每個格點、每一層都驗證一次「這裡有沒有一張牌」，由上層往下層、被上層蓋住的描邊不看。
 * 案例來自 log 20261205_141213（活動關：杯子蛋糕、涼亭、紫丁香圖片牌）與先前的 log。
 */
class LatticeScanTest {
    private fun near(a: Analysis, l: Int, t: Int, d: Int = 5): Tile? = a.tiles.firstOrNull { abs(it.l - l) <= d && abs(it.t - t) <= d }

    /**
     * #1872：v2.2 點了 (181,619) 的七條，托盤沒有變（遊戲不接受；#1913 同樣的情形，下一張截圖顯示「Locked by left and right」）
     * —— 它左邊是杯子蛋糕圖片牌，v2.2 整張沒看到。v2.3 找到兩邊的杯子蛋糕，七條和二條都被夾住。
     */
    @Test fun cupcakesAreFoundAndLockTheirNeighbours() {
        val r = Fixtures.run("141213_001944")
        for ((l, t) in listOf(56 to 618, 559 to 619, 359 to 453, 359 to 758)) {
            val c = near(r.a, l, t)
            assertNotNull("杯子蛋糕 ($l,$t) 要找到：${r.a.tiles}", c)
            assertTrue(c!!.inferred)
        }
        val b7 = r.a.tiles[Fixtures.tileAt(r.a, 181, 619)]
        assertTrue("七條左邊是杯子蛋糕、右邊是九條：L=${b7.leftN} R=${b7.rightN}", b7.sideLocked)
        val b2 = r.a.tiles[Fixtures.tileAt(r.a, 431, 619)]
        assertTrue("二條左邊是九條、右邊是杯子蛋糕：L=${b2.leftN} R=${b2.rightN}", b2.sideLocked)
        assertFalse("不會再選這兩張：${r.plan.why}", r.plan.tile?.let { it === b7 || it === b2 } ?: false)
    }

    /** #1873 同一個盤面：v2.2 點了右邊被杯子蛋糕夾住的二條，同樣是 Locked。 */
    @Test fun secondFailedTapIsLockedToo() {
        val r = Fixtures.run("141213_001945")
        assertTrue(r.a.tiles[Fixtures.tileAt(r.a, 431, 619)].sideLocked)
    }

    /** #1945：快結束時盤面上有 4 張可點的杯子蛋糕（兩對），v2.2 一張都沒看到。現在都找到、可點、看起來是同一種。 */
    @Test fun nearEndBoardHasTwoFreeCupcakePairs() {
        val r = Fixtures.run("141213_002017")
        val cups = listOf(56 to 618, 559 to 618, 359 to 453, 359 to 759).map { (l, t) ->
            r.a.tiles.indices.firstOrNull { abs(r.a.tiles[it].l - l) <= 5 && abs(r.a.tiles[it].t - t) <= 5 } ?: error("($l,$t) 沒找到：${r.a.tiles}")
        }
        for (i in cups) assertTrue("${r.a.tiles[i]} 要可點", r.a.tiles[i].free)
        val types = cups.map { r.rf.type[it] }.toSet()
        assertEquals("4 張杯子蛋糕是同一種：$types", 1, types.size)
        assertTrue(types.first() >= 0)
        // 中間一列：發、八條、梅都被夾住（左右各有一張）
        for ((l, t) in listOf(181 to 618, 305 to 619, 432 to 619)) assertTrue("($l,$t)", r.a.tiles[Fixtures.tileAt(r.a, l, t)].sideLocked)
    }

    /**
     * 2026-12-05 實機熊貓活動牌：外框是亮綠竹子、牌面是滿版圖片，沒有可用的米白底或黑邊。
     * 這是顏色無關方塊偵測的回歸案例；4 張都必須先進入盤面，後面的未知牌聚類才有機會把它們配對。
     */
    @Test fun colouredPictureFramesAreDetectedAndClustered() {
        val r = Fixtures.run("panda_picture_tiles")
        val pandas = listOf(44 to 444, 555 to 602, 172 to 1068, 428 to 1068).map { (l, t) ->
            near(r.a, l, t, 7) ?: error("熊貓圖片牌 ($l,$t) 沒找到：${r.a.tiles}")
        }
        assertTrue("圖片牌必須有完整牌面", pandas.all { it.face?.full == true })
        val types = pandas.map { p -> r.rf.type[r.a.tiles.indexOf(p)] }.toSet()
        assertEquals("4 張熊貓應被視為同一未知種類：$types", 1, types.size)
        assertTrue("未知圖片牌必須可供規劃配對：$types", types.first() >= TileBank.ONLINE_BASE)
    }

    /**
     * #1949（開局）：右下角的鳶尾上緣被上層牌蓋住，只看得到左緣下段（規則 C）；上層牌的底邊緊接著鳶尾牌面，
     * 看起來像一條上緣 —— 但「再往下半列」那個位置的假牌下半截是盤面底色，不能算。
     */
    @Test fun higherTileBottomEdgeIsNotALowerTileTop() {
        val r = Fixtures.run("141213_002021")
        assertNull("(556,1153) 不是牌", near(r.a, 556, 1153))
        assertNotNull("鳶尾 (557,1082)", near(r.a, 557, 1082))
        assertNotNull("杯子蛋糕 (359,453)", near(r.a, 359, 453))
        assertNotNull("杯子蛋糕 (359,758)", near(r.a, 359, 758))
        // 這一步實機點了 (250,476) 的玫瑰而且成功
        assertTrue(r.a.tiles[Fixtures.tileAt(r.a, 250, 476)].free)
    }

    /**
     * 樓梯狀疊牌（每往下一階低一層、下半列）：上緣都被上一階蓋住，只看得到左緣下段。
     * 上一階的底邊（深紅）正下方的「柔」的邊不能當成上緣，否則會在錯半列的位置找到假牌（190327 #5、182846 #134）。
     */
    @Test fun staircaseTilesWithHiddenTops() {
        val r = Fixtures.run("190327_00005")
        for ((l, t) in listOf(247 to 859, 259 to 952, 271 to 1045)) assertNotNull("($l,$t)", near(r.a, l, t))
        for ((l, t) in listOf(249 to 940, 266 to 1120)) assertNull("($l,$t) 是假牌", near(r.a, l, t, 4))
        val mid = r.a.tiles[Fixtures.tileAt(r.a, 259, 952)]
        assertTrue("(259,952) 被上一階壓住", mid.covered)
        val r2 = Fixtures.run("182846_00134")
        assertNull("高 5 層的假牌會蓋住看得到的六筒", near(r2.a, 89, 755))
        assertNotNull(near(r2.a, 247, 859))
    }

    /** 白板的黑框內框：偏移剛好接近格點上「右下半格、高 4 層」，但下面沒有牌撐著 —— 懸空的不算（174644 #407、20261205 #1972）。 */
    @Test fun whiteDragonFrameIsNotATile() {
        assertNull(near(Fixtures.run("174644_00407").a, 572, 621))
        val r = Fixtures.run("141213_002044")
        assertNull(near(r.a, 74, 489))
        assertTrue("這一步實機點了 (33,745) 而且成功", r.a.tiles[Fixtures.tileAt(r.a, 33, 745)].free)
    }

    /** 實機點了而且成功的牌，加上格點掃描後仍然可點（全部 106 次見 更新-v2.3.md；這裡留幾個代表）。 */
    @Test fun successfulTapsStayFree() {
        for ((f, l, t) in listOf(Triple("141213_002028", 534, 745), Triple("141213_002000", 181, 924), Triple("141213_002021", 250, 476))) {
            val r = Fixtures.run(f)
            val x = r.a.tiles[Fixtures.tileAt(r.a, l, t)]
            assertTrue("$f ($l,$t) covered=${x.covered} L=${x.leftN} R=${x.rightN}", x.free)
        }
    }

    /** 格點掃描找到的牌一定有格點座標，而且和種子同一群；壓住它的牌一定比它高 1 層以上、左右上下在半格內。 */
    @Test fun inferredTilesHaveConsistentLattice() {
        for (f in listOf("141213_001944", "141213_002021", "114858_00034", "083726_00676")) {
            val a = Fixtures.run(f).a
            val gc = a.tiles.filter { !it.inferred && it.gc >= 0 }.groupBy { it.gc }.maxByOrNull { it.value.size }!!.key
            for (t in a.tiles.filter { it.inferred }) {
                assertEquals("$f $t", gc, t.gc)
                for (k in t.coverers) {
                    val o = a.tiles[k]
                    assertTrue("$f $t 被 $o 壓", o.gz - t.gz >= 1 && abs(o.gi - t.gi) <= 1 && abs(o.gj - t.gj) <= 1)
                }
            }
            assertTrue("$f 種子數 ${a.seeds}", a.seeds in 1 until a.tiles.size)
        }
    }

    /**
     * 點了被夾住的牌，遊戲會顯示「Locked by left and right」並把那張牌整張蓋上一層灰（米白 245 → 145）。
     * 牌面沒有米白色時改用大片的灰當底色校正，灰掉的發仍認得出是發（v2.2：不確定、距離 36）。
     */
    @Test fun greyedLockedTileIsStillRecognised() {
        val r = Fixtures.run("141213_002017")
        val i = Fixtures.tileAt(r.a, 181, 618)
        assertEquals("DG", TileBank.name(r.rf.type[i]))
    }

    /** Out of space 彈窗的 4 張縮小示意牌不掃描（仍要判讀成彈窗）。 */
    @Test fun popupIsNotScanned() {
        val a = Vision.analyze(Fixtures.img("184916_00059"))
        assertTrue(a.looksLikeOutOfSpace)
        assertEquals(a.seeds, a.tiles.size)
    }
}
