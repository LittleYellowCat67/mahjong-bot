package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * v2.8：12/06 log 180549（vivo V2446，17:25～18:05，第 13 關 14 次嘗試）與使用者的兩張截圖。
 *  - 廣告：AppLovin「Top Lords」結束畫面的細 X、Meta 受保護視窗（截圖全黑）
 *  - 規劃：最後手段（最佳猜測就是托盤裡的種類）、托盤裡讀不到的牌
 */
class V28Test {
    @Before fun setUp() { Fixtures.bank(); Planner.hiddenTray = emptyList() }

    private fun load(path: String): Img {
        val b = ImageIO.read(File(path)) ?: error("cannot read $path")
        return Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width))
    }
    private fun v28(name: String) = load("src/test/resources/v28/$name")
    /** 半解析度的 log 截圖放大 2 倍（模擬實機 720×1600） */
    private fun up2(i: Img): Img {
        val w = i.w * 2; val h = i.h * 2
        return Img(w, h, IntArray(w * h) { val x = (it % w) / 2; val y = (it / w) / 2; i.px[y * i.w + x] })
    }

    // ---------------------------------------------------------------- 廣告 X

    /** 使用者截圖：X 中心 (667,110)，筆畫 2～3 px。v2.7 每 2 px 搜一格，只有 x=667 那一格成立 → 找不到。 */
    @Test fun applovinEndCardThinX_isFound() {
        val h = AdX.find(v28("applovin_endcard_x.jpg"))
        assertNotNull(h)
        assertTrue("x=${h!!.x}", abs(h.x - 667) <= 3); assertTrue("y=${h.y}", abs(h.y - 110) <= 3)
        // log 17:34:23 存下的半解析度廣告截圖（同一個結束畫面）
        val h2 = AdX.find(up2(v28("applovin_endcard_x_half.jpg")))
        assertNotNull(h2)
        assertTrue(abs(h2!!.x - 667) <= 4 && abs(h2.y - 110) <= 4)
    }

    /** 逐像素搜尋不能多出誤判：盤面截圖、結果畫面、舊的廣告截圖都不能有 X（角落裡的牌、按鈕、文字） */
    @Test fun noFalseXOnGameScreens() {
        val dirs = listOf("src/test/resources/frames", "src/test/resources/screens")
        var n = 0
        for (d in dirs) for (f in File(d).listFiles()!!.filter { it.name.endsWith(".jpg") }) {
            val img = load(f.path)
            assertNull("${f.name}", AdX.find(img)); n++
        }
        assertNull(AdX.find(v28("endgame_wardrobe.jpg")))
        assertTrue(n > 40)
    }

    /** 曾試過「筆畫取 3×3 鄰域」：中文字（廣告、下一關）、Google Play 字樣被當成 X。舊的廣告截圖都要維持沒有 X。 */
    @Test fun noFalseXOnOldAdShots() {
        for (n in listOf("noskip_225808_135", "noskip_225832_987", "noskip_230340_605", "noskip_230940_870", "noskip_232241_316",
                "noskip_232616_516", "unity_store_pill", "applovin_skip_icon", "applovin_skip_icon_video", "applovin_skip_pill_light")) {
            val f = File("src/test/resources/ads/$n.jpg")
            if (!f.exists()) continue
            var img = load(f.path); if (img.w < 700) img = up2(img)
            assertNull(n, AdX.find(img))
        }
    }

    // ---------------------------------------------------------------- 受保護的廣告視窗（全黑）

    @Test fun secureBlackFrame_isBlackout() {
        assertTrue(AdX.blackout(v28("meta_secure_black.jpg")))            // 18:02 的盤面截圖（只有懸浮面板與控制列）
        assertTrue(AdX.blackout(up2(v28("meta_secure_black_half.jpg"))))  // 18:01:12 的廣告截圖
    }

    @Test fun gameScreens_areNeverBlackout() {
        var n = 0
        for (d in listOf("src/test/resources/frames", "src/test/resources/screens"))
            for (f in File(d).listFiles()!!.filter { it.name.endsWith(".jpg") }) { assertFalse(f.name, AdX.blackout(load(f.path))); n++ }
        assertFalse(AdX.blackout(v28("endgame_wardrobe.jpg")))
        assertFalse(AdX.blackout(v28("applovin_endcard_x.jpg")))      // 變暗的廣告結束畫面不是全黑
        assertTrue(n > 40)
    }

    /** Meta「Close Ad」節點 [612,81][720,135] 的中心 */
    @Test fun blindCloseSpot() {
        assertEquals(666 to 108, AdX.blindClose(720, 1600))
        assertEquals(999 to 162, AdX.blindClose(1080, 2400))
    }

    // ---------------------------------------------------------------- 規劃

    private val unit = 106f
    private fun face() = Face(IntArray(Face.W * Face.H * 3) { 200 }, null)
    private fun tile(k: Int): Tile {
        val l = 20 + (k % 4) * 170; val t = 300 + (k / 4) * 170
        return Tile(l, t, l + (unit * 1.18f).toInt(), t + (unit * 1.4f).toInt(), false, false).also { it.face = face() }
    }
    private fun sure(c: Int) = TileBank.Recog(c, 3f, -1, 40f, TileBank.Conf.SURE)
    private fun weakAt(c: Int, d: Float, second: Int = -1, d2: Float = d + 3f) = TileBank.Recog(c, d, second, d2, TileBank.Conf.WEAK,
        listOf(c to d) + if (second >= 0) listOf(second to d2) else emptyList())
    private fun frame(tiles: List<Tile>, recs: List<TileBank.Recog>, tray: List<TileBank.Recog>): RecFrame {
        val a = Analysis(720, 1600, unit, tiles, emptyList())
        val type = IntArray(tiles.size) { if (recs[it].sure) recs[it].cls else -1 }
        return RecFrame(a, recs.toTypedArray(), type, BooleanArray(tiles.size), tray)
    }

    /**
     * 17:58:43：托盤 [N4,N24,F_hyacinth]，(212,563) 的最佳猜測是 N4（#104，距離 38）。v2.7 因為 > 28 判「不像」→ 重開。
     * 最佳猜測就在托盤裡：點它（猜錯 = 托盤滿 = 一樣重開）。
     */
    @Test fun lastResort_bestGuessInTray_isProbed() {
        val tray = listOf(sure(1), sure(2), sure(3))
        val p = Planner.plan(frame(listOf(tile(0), tile(1)), listOf(sure(9), weakAt(2, 38f, second = 7, d2 = 45f)), tray),
            emptyList(), null, Planner.RECHECKS_BEFORE_PROBE)
        assertEquals(Status.PROBE, p.status)
        assertEquals(2, p.type)
        // 最佳猜測不在托盤、距離又遠：維持判死局（不亂點）
        val q = Planner.plan(frame(listOf(tile(0), tile(1)), listOf(sure(9), weakAt(7, 38f, second = 2, d2 = 60f)), tray),
            emptyList(), null, Planner.RECHECKS_BEFORE_PROBE)
        assertEquals(Status.NO_SAFE_MOVE, q.status)
        // 最佳猜測在托盤但離譜（> 70）：不點
        val r = Planner.plan(frame(listOf(tile(0), tile(1)), listOf(sure(9), weakAt(2, 90f)), tray),
            emptyList(), null, Planner.RECHECKS_BEFORE_PROBE)
        assertEquals(Status.NO_SAFE_MOVE, r.status)
    }

    /**
     * 17:30:04：放入 N12 後牌已離開盤面，畫面托盤仍讀到 2 張 → v2.7 改信畫面，再放一張 → Out of space。
     * 讀不到的牌記在 hiddenTray：規劃器把托盤當成 3 張，只走配對（這裡沒有能配的 → 死局，不會再放一張塞滿）。
     */
    @Test fun hiddenTrayTile_countsAsOccupied() {
        val tiles = listOf(tile(0), tile(1))
        val rf = frame(tiles, listOf(sure(5), sure(6)), listOf(sure(1), sure(2)))
        assertEquals(Status.PLACE, Planner.plan(rf, emptyList(), null, 0).status)
        Planner.hiddenTray = listOf(12)
        val p = Planner.plan(rf, emptyList(), null, 0)
        assertEquals(Status.NO_SAFE_MOVE, p.status)
        assertTrue(p.trayNote, p.trayNote.contains("看不到的 1 張"))
        // 讀不到的牌種類已知：盤面上同種的牌可以配它
        val rf2 = frame(tiles, listOf(sure(5), sure(12)), listOf(sure(1), sure(2)))
        val m = Planner.plan(rf2, emptyList(), null, 0)
        assertEquals(Status.MATCH, m.status); assertEquals(12, m.type)
        Planner.hiddenTray = emptyList()
    }

    /**
     * 使用者 12/06 截圖：收尾剩 4 張（風信子、八條各一張被上面的衣櫃壓住；兩張衣櫃圖片牌），托盤 [風信子, 八條]。
     * v2.7：上面那張衣櫃被判「壓於?」（衣櫃側板的直線被當成從上方伸進來的牌），兩張衣櫃的牌面又被誤遮一條、
     * 沒有完整牌面 → 不建立新種類、也不探測 → 一直「重新截圖」，最後判沒有進展而重開。
     * v2.8：兩張衣櫃都可點、配成同一個新種類，先點上面那張（拿掉後露出風信子和八條，正好配托盤）。
     */
    @Test fun endgameWardrobePictureTiles_arePaired() {
        Fixtures.bank()
        val a = Vision.analyze(v28("endgame_wardrobe.jpg"))
        val top = a.tiles.first { abs(it.l - 295) <= 6 && abs(it.t - 821) <= 6 }
        assertFalse("上面的衣櫃沒有被壓住", top.covered)
        val rf = Recognizer.recognize(a)
        val p = Planner.plan(rf, emptyList(), null, 0)
        assertEquals(p.detail, Status.PAIR, p.status)
        assertTrue(p.type >= TileBank.ONLINE_BASE)
        val left = a.tiles.first { abs(it.l - 181) <= 6 && abs(it.t - 911) <= 6 }
        assertEquals(rf.type[a.tiles.indexOf(top)], rf.type[a.tiles.indexOf(left)])
        assertEquals(2, a.tray.size)
    }

    @Test fun readTray_hiddenAgreesWithModel() {
        val r = Planner.readTray(listOf(sure(1), sure(2)), listOf(1, 2, 12), hidden = listOf(12))
        assertEquals(3, r.types.size); assertTrue(r.note, r.note.startsWith("記錄"))
        val s = Planner.readTray(listOf(sure(1), sure(2)), null, hidden = listOf(-1))
        assertEquals(1, s.unknown)
    }
}
