package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * v2.9：畫面分類（使用者 12/07 的四張截圖：離開遊戲對話框、關卡選單、關卡中的「Elite Tile Collection」提示、首頁 Level 13）。
 */
class V29Test {
    private fun load(path: String): Img {
        val b = ImageIO.read(File(path)) ?: error("cannot read $path")
        return Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
    }
    private fun v29(n: String) = load("src/test/resources/v29/$n")

    /** 門上的紙窗被光照亮（y 900～973）被當成棕褐色按鈕 → v2.8 以前首頁的 Level 13 被丟掉，同步關卡找不到首頁 */
    @Test fun kungFuPandaHome_level13() {
        val img = v29("home_level13.jpg")
        assertEquals(Screens.Scene.HOME, Screens.scene(img))
        assertEquals(13, Screens.levelNumber(img))
    }

    /** 首頁按返回鍵跳出的「Quit」：只能點 X（660,557），不能是中間的 Quit 按鈕 */
    @Test fun quitDialog_closeIsTheX() {
        val img = v29("quit_dialog.jpg")
        assertEquals(Screens.Scene.QUIT, Screens.scene(img))
        val x = Screens.quitDialog(img)!!
        assertTrue("x=${x.x}", abs(x.x - 658) <= 10); assertTrue("y=${x.y}", abs(x.y - 557) <= 10)
        assertNull("Quit 按鈕不能被當成主要按鈕", Screens.primaryButton(img))
    }

    @Test fun optionsMenu_restartAndClose() {
        val img = v29("options_menu.jpg")
        assertEquals(Screens.Scene.OPTIONS, Screens.scene(img))
        val o = Screens.options(img)!!
        assertTrue(abs(o.restart.cx - 565) <= 12 && abs(o.restart.cy - 1304) <= 12)
        assertTrue(abs(o.close.x - 660) <= 10 && abs(o.close.y - 253) <= 10)
    }

    @Test fun levelWithBanner_isLevel() {
        assertEquals(Screens.Scene.LEVEL, Screens.scene(v29("level_popup.jpg")))
    }

    /** 舊的測試畫面分類不變：盤面幀都是關卡（或 Out of space），首頁、結果畫面、Out of space、全黑都認得 */
    @Test fun oldScreens_classified() {
        for (f in File("src/test/resources/frames").listFiles()!!.filter { it.name.endsWith(".jpg") }) {
            val sc = Screens.scene(load(f.path))
            assertTrue("${f.name} -> $sc", sc == Screens.Scene.LEVEL || sc == Screens.Scene.OOS || (f.name.startsWith("rate_us") && sc == Screens.Scene.POPUP))
        }
        val dir = "src/test/resources/screens/"
        assertEquals(Screens.Scene.HOME, Screens.scene(load(dir + "home_level.jpg")))
        assertEquals(Screens.Scene.RESULT, Screens.scene(load(dir + "result_brilliant.jpg")))
        assertEquals(Screens.Scene.RESULT, Screens.scene(load(dir + "daily_victories.jpg")))
        assertEquals(Screens.Scene.OOS, Screens.scene(load(dir + "oos_free_running.jpg")))
        assertEquals(Screens.Scene.BLACK, Screens.scene(load("src/test/resources/v28/meta_secure_black.jpg")))
        // 這些都不能被當成離開遊戲對話框或關卡選單（會被點 X）
        for (n in listOf("home_level", "result_brilliant", "daily_victories", "oos_free_running", "085739_000462", "085739_000463", "085739_000475")) {
            val img = load("$dir$n.jpg")
            assertNull(n, Screens.quitDialog(img)); assertNull(n, Screens.options(img))
        }
        assertNotNull(Screens.dialogClose(v29("quit_dialog.jpg")))
    }

    /**
     * v2.10（12/07 log 085107）：一開始就全黑（遊戲自己的視窗截不到），只看得到我們的面板和控制列。
     * 舊的 looksBlank 被面板的字擋住（不成立）→ 改用無障礙截圖的後備從沒啟動；AdX.blackout 認得出來。
     */
    @Test fun blackWithOverlay_isBlackout() {
        val b = ImageIO.read(File("src/test/resources/v29/game_black_start.jpg"))
        val raw = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width))
        assertTrue(AdX.blackout(raw))
        assertTrue("舊的判斷被面板擋住（記錄 v2.9 的錯誤）", !raw.looksBlank())
        assertEquals(Screens.Scene.BLACK, Screens.scene(v29("game_black_start.jpg")))
    }
}
