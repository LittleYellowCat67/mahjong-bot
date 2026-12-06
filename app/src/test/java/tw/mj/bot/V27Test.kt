package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/** v2.7：關卡編號 OCR、托盤可見、首頁、彈窗 X、記憶牌、收尾後備偵測、各階段耗時、面板統計、錄影位元率。 */
class V27Test {
    private fun screen(name: String): Img {
        val b = ImageIO.read(File("src/test/resources/screens/$name.jpg"))
        return Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(720)
    }
    private fun frame(name: String) = Fixtures.img(name).scaledToWidth(720)

    // ---------- LevelOcr / Screens ----------
    @Test fun levelOcrHomeAndResult() {
        val home = screen("home_level")
        assertEquals(2, Screens.levelNumber(home))
        assertTrue(Screens.isHome(home))
        assertEquals(2, Screens.levelNumber(screen("result_brilliant")))
        assertFalse("結果畫面不是首頁", Screens.isHome(screen("result_brilliant")))
    }

    @Test fun levelOcrLog085739() {
        assertEquals(11, Screens.levelNumber(screen("085739_000462")))   // 過關結果畫面（綠色按鈕 Level 11）
        val home = screen("085739_000475")
        assertTrue(Screens.isHome(home))
        assertEquals(11, Screens.levelNumber(home))
    }

    @Test fun spinnerIsNotOutOfSpace() {
        // log 085739 #463：過關畫面「Collect」轉圈，舊版判成 Out of space
        assertNull(Screens.outOfSpace(screen("085739_000463")))
    }

    @Test fun trayVisibleOnlyInLevels() {
        for (n in listOf("memory_tiles_1", "memory_tiles_3", "cupcake_lone_tile", "172534_001000", "083726_00624"))
            assertTrue(n, Vision.trayVisible(frame(n)))
        assertFalse(Vision.trayVisible(screen("085739_000475")))
        assertFalse(Vision.trayVisible(screen("085739_000462")))
        assertFalse(Vision.trayVisible(frame("rate_us_popup")))
        assertFalse(Vision.trayVisible(frame("184916_00059")))      // 變暗的 Out of space 彈窗
        assertFalse(Vision.trayVisible(screen("home_level")))
    }

    @Test fun endgameStallFramesAreLevels() {
        // log 085739 08:45～08:46「卡住不出牌」：收尾只剩幾張牌時被當成 Out of space 示意牌。托盤看得到 → v2.7 不再當彈窗
        for (n in listOf("085739_000447", "085739_000450")) {
            val img = frame(n)
            assertTrue(n, Vision.trayVisible(img))
            assertNull(n, Screens.outOfSpace(img))
            assertTrue(n, Vision.analyze(img).tiles.size >= 4)
        }
        // 真的彈窗：托盤看不到
        assertFalse(Vision.trayVisible(screen("oos_free_running")))
        assertFalse(Vision.trayVisible(screen("oos_free_statusbar")))
    }

    @Test fun rateUsPopupCloseX() {
        val img = frame("rate_us_popup")
        assertNull("彈窗上沒有可以按的主要按鈕（絕不按 Rate Us）", Screens.primaryButton(img))
        val x = Screens.dialogClose(img)
        assertNotNull(x)
        assertTrue("X 在右上角 (${x!!.x},${x.y})", x.x in 610..700 && x.y in 480..580)
    }

    // ---------- 收尾後備偵測 ----------
    @Test fun loneTileFallback() {
        val img = frame("cupcake_lone_tile")
        assertTrue(Vision.analyze(img).tiles.isEmpty())
        val lone = Vision.loneTiles(img)
        assertEquals(1, lone.size)
        val r = lone[0]
        assertTrue(r.joinToString(), r[0] in 160..200 && r[1] in 270..310 && r[2] in 290..330 && r[3] in 440..480)
        for (n in listOf("memory_tiles_1", "172534_001000")) assertTrue(n, Vision.loneTiles(frame(n)).isEmpty())
    }

    // ---------- 記憶牌 ----------
    @Test fun memoryBacksRecognised() {
        Fixtures.bank()
        for (k in 1..5) {
            val a = Vision.analyze(frame("memory_tiles_$k"))
            val rf = Recognizer.recognize(a)
            val backs = rf.memBack.count { it }
            // 截圖 3 大部分背面被壓住（只露出一小條），其他每張都有好幾張
            assertTrue("memory_tiles_$k 背面 $backs 張", backs >= (if (k == 3) 1 else 3))
            // 背面不能被當成某一種牌（舊版被聚成一個線上種類，兩兩配對）
            for (i in a.tiles.indices) if (rf.memBack[i]) assertEquals(-1, rf.type[i])
        }
        // 一般關卡沒有記憶牌
        val rf = Recognizer.recognize(Vision.analyze(frame("172534_001000")))
        assertEquals(0, rf.memBack.count { it })
    }

    private fun tile(k: Int) = Tile(20 + k * 130, 400, 20 + k * 130 + 110, 530)
    private fun memFrame(types: IntArray, backs: BooleanArray): RecFrame {
        val tiles = types.indices.map { tile(it) }
        val a = Analysis(720, 1600, 110f, tiles, emptyList())
        return RecFrame(a, arrayOfNulls(tiles.size), types.copyOf(), BooleanArray(tiles.size), emptyList(), backs)
    }

    @Test fun memoryTilesLogic() {
        val m = MemoryTiles()
        val all = { _: Int -> true }
        // 三張背面，都不知道圖案 → 探索最左上的
        var rf = memFrame(intArrayOf(-1, -1, -1), booleanArrayOf(true, true, true))
        m.apply(rf)
        assertNull(m.pairTap(rf, all, 0, 4))
        assertEquals(0, m.exploreTap(rf, all))
        m.noteFlip(rf.a.tiles[0])
        // 翻開了：是第 5 種 → 記住
        rf = memFrame(intArrayOf(5, -1, -1), booleanArrayOf(false, true, true))
        m.apply(rf)
        assertEquals(5, m.knownAt(rf.a.tiles[0].l, rf.a.tiles[0].t))
        assertEquals(1, m.exploreTap(rf, all))
        m.noteFlip(rf.a.tiles[1])            // 翻第二張：第 0 張翻回去
        rf = memFrame(intArrayOf(-1, 7, -1), booleanArrayOf(true, false, true))
        val note = m.apply(rf)
        assertTrue(note, note.contains("已記住 2"))
        assertEquals("背面已知圖案代入給規劃器", 5, rf.type[0])
        m.noteFlip(rf.a.tiles[2])
        rf = memFrame(intArrayOf(-1, -1, 5), booleanArrayOf(true, true, false))
        m.apply(rf)
        // 第 2 張翻開是 5，第 0 張已知也是 5 → 翻第 0 張自動消去
        val p = m.pairTap(rf, all, 0, 4)
        assertNotNull(p); assertEquals(0, p!!.first)
        // 托盤只剩 1 格空位：不翻（兩張要一起進托盤）
        assertNull(m.pairTap(rf, all, 3, 4))
        // 被壓住的不點
        assertNull(m.pairTap(rf, { it != 0 }, 0, 4))
        m.noteAutoPair(rf.a.tiles[2], rf.a.tiles[0])
        assertEquals(1, m.autoPairs)
        assertEquals(-1, m.knownAt(rf.a.tiles[0].l, rf.a.tiles[0].t))
        m.forget(rf.a.tiles[1].l, rf.a.tiles[1].t)
        assertEquals(-1, m.knownAt(rf.a.tiles[1].l, rf.a.tiles[1].t))
    }

    @Test fun memoryTilesBothKnownBacks() {
        val m = MemoryTiles()
        val all = { _: Int -> true }
        // 依序翻開 0（=3）和 1（=3）但當時沒機會配：之後兩張都是背面 → 先翻第一張
        m.noteFlip(tile(0)); m.apply(memFrame(intArrayOf(3, -1), booleanArrayOf(false, true)))
        m.noteFlip(tile(1)); m.apply(memFrame(intArrayOf(-1, 3), booleanArrayOf(true, false)))
        m.noteOtherTap()
        val rf = memFrame(intArrayOf(-1, -1), booleanArrayOf(true, true))
        m.apply(rf)
        assertEquals(0, m.pairTap(rf, all, 0, 4)!!.first)
    }

    // ---------- 各階段耗時 ----------
    @Test fun phaseClockReport() {
        val c = PhaseClock()
        c.resetRun()
        c.add(PhaseClock.SHOT, 30); c.add(PhaseClock.ANALYZE, 60); c.add(PhaseClock.ANALYZE, 10)
        val t0 = System.currentTimeMillis()
        val r = c.stepReport(t0 + 1000)
        assertTrue(r, r.contains("截圖 30ms"))
        assertTrue(r, r.contains("分析 70ms"))
        assertTrue(r, r.contains("其他"))
        c.add(PhaseClock.PLAN, 5)
        c.stepReport(t0 + 1100)
        val lv = c.levelSummary()
        assertTrue(lv, lv.startsWith("本關 2 步"))
        assertTrue(c.runSummary(), c.runSummary().contains("分析"))
        val x = c.time(PhaseClock.RECOG) { 42 }
        assertEquals(42, x)
        c.newLevel()
        assertTrue(c.levelSummary().startsWith("本關 0 步"))
    }

    @Test fun runStatsPanel() {
        val s = RunStats()
        s.start(0)
        s.level = 8
        s.newLevel(5_000)
        s.adMs = 95_000; s.ads = 3
        val p = s.panel(3_725_000)
        assertTrue(p, p.startsWith("第 8 關  1:02:00"))
        assertTrue(p, p.contains("總時間 1:02:05"))
        assertTrue(p, p.contains("廣告 1:35（3 次）"))
        s.win(); assertEquals(9, s.level)                 // 讀不到按鈕上的編號：+1
        s.pendingLevel = 12; s.win(); assertEquals(9, s.level)
        s.newLevel(4_000_000); assertEquals(12, s.level)  // 按鈕上讀到的優先
        s.stop(5_000_000); assertEquals(5_000_000, s.runMs(9_000_000))
    }

    @Test fun recorderBitrate() {
        assertEquals(6_000_000, RecMath.bitrate(5, 720 * 1600))
        assertEquals(12_000_000, RecMath.bitrate(1, 720 * 1600))
        assertEquals(300_000, RecMath.bitrate(100, 720 * 1600))
        assertEquals(2_000_000, RecMath.bitrate(5, 360 * 800))     // 一半解析度 = v2.6 的設定
    }
}
