package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * v2.1 非盤面畫面：測試者 2026-12-04 的截圖（src/test/resources/screens）與 log 中的彈窗／盤面截圖。
 * 回報：「這個情況下 revive 沒有按下來」「這是過關之後的樣子」。
 */
class ScreensTest {
    private fun shot(name: String): Img {
        val b = ImageIO.read(File("src/test/resources/screens/$name.jpg")) ?: error(name)
        return Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width))
    }

    @Test fun outOfSpaceButtonsFromTesterScreenshots() {
        for (n in listOf("oos_free_running", "oos_free_statusbar")) {
            val o = Screens.outOfSpace(shot(n))
            assertNotNull(n, o)
            o!!
            // 截圖量到的範圍：Revive (133..586, 811..935)、Restart (132..588, 957..1075)
            assertTrue("$n revive ${o.revive}", o.revive.cy in 811..935 && o.revive.cx in 300..420)
            assertTrue("$n restart ${o.restart}", o.restart.cy in 957..1075 && o.restart.cx in 300..420)
            assertTrue("$n Free 標籤 ${o.freePx}", o.free)
            // v2.0 固定點的 (360,1090) 不在 Restart 按鈕上：這就是彈窗卡住的原因
            assertFalse("v2.0 的點擊位置落在按鈕外", 1090 in o.restart.y0..o.restart.y1)
            assertNull("彈窗不是過關畫面", Screens.primaryButton(shot(n)))
        }
    }

    @Test fun outOfSpaceAtDifferentHeight() {
        // 184916 的彈窗位置比測試者截圖低約 70 px：偵測不依固定座標
        val o = Screens.outOfSpace(Fixtures.img("184916_00059"))
        assertNotNull(o)
        assertTrue(o!!.revive.cy in 882..997 && o.restart.cy in 1029..1143)
    }

    @Test fun postWinScreensHaveOnePrimaryButton() {
        val r = Screens.primaryButton(shot("result_brilliant"))!!
        assertEquals(Screens.Kind.GREEN, r.kind)
        assertTrue("Brilliant! 的 Level 按鈕 ${r.b}", r.b.cy in 1140..1256 && r.b.cx in 300..420)
        val d = Screens.primaryButton(shot("daily_victories"))!!
        assertEquals(Screens.Kind.GREEN, d.kind)
        assertTrue("Daily Victories 的 OK ${d.b}", d.b.cy in 1192..1310 && d.b.cx in 300..420)
        val h = Screens.primaryButton(shot("home_level"))!!
        assertEquals(Screens.Kind.ORANGE, h.kind)
        assertTrue("首頁 Level 按鈕 ${h.b}", h.b.cy in 1258..1380 && h.b.cx in 300..420)
        for (n in listOf("result_brilliant", "daily_victories", "home_level")) assertNull(n, Screens.outOfSpace(shot(n)))
    }

    @Test fun noButtonsOnBoardFrames() {
        // 盤面截圖不可被當成彈窗或過關畫面（否則會點到盤面中間）。log 全部 845 張盤面截圖的結果記在 更新-v2.1.md。
        val boards = File("src/test/resources/frames").listFiles()!!.filter { it.name.endsWith(".jpg") && !it.name.startsWith("184916_00059") }
        assertTrue(boards.size >= 20)
        for (f in boards) {
            val img = Fixtures.img(f.name.removeSuffix(".jpg"))
            assertNull("${f.name} 誤判為 Out of space", Screens.outOfSpace(img))
            assertNull("${f.name} 誤判為過關畫面", Screens.primaryButton(img))
        }
    }

    @Test fun nonGameScreensHaveNoTiles() {
        // 過關後的畫面在 Vision 看來是「沒有牌、沒有托盤」→ 進入非關卡流程（不會當成盤面規劃）
        for (n in listOf("result_brilliant", "daily_victories", "home_level")) {
            val a = Vision.analyze(shot(n))
            assertEquals(n, 0, a.tiles.size.toLong())
            assertEquals(n, 0, a.tray.size.toLong())
        }
    }
}
