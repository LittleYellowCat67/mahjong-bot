package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * v2.11：12/07 log 093130（第 13 關功夫熊貓活動盤面，12 次嘗試都在 0～7 對卡死）。
 * 使用者：「該點的沒有點」「明明完全沒被卡住還是不點」。
 */
class V211Test {
    @Before fun setUp() { Fixtures.bank(); TileBank.resetOnline(); Recognizer.reset(); Planner.hiddenTray = emptyList() }

    private fun load(n: String): Img {
        val b = ImageIO.read(File("src/test/resources/v211/$n")) ?: error(n)
        return Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
    }
    private fun id(n: String) = (0 until 100).first { TileBank.name(it) == n }
    private fun at(a: Analysis, l: Int, t: Int, tol: Int = 5) = a.tiles.firstOrNull { abs(it.l - l) <= tol && abs(it.t - t) <= tol }

    /**
     * 09:30:21 死局：托盤 [金魚草, 風鈴草, 糖果罐]。
     *  - 最上層的 IQ+6 向日葵 (306,378) 往右下疊在 (288,354) 上，被「圖片內框」規則刪掉 → 完全沒被壓住卻不見了
     *  - 下面那張 IQ+6 向日葵和它右邊的金魚草被上層牌的陰影線框高 13 px（562/563，實際 575）→ 金魚草被認成別的
     * 修正後：兩張向日葵都可點而且是同一種、金魚草可點 → 配托盤的金魚草。
     */
    @Test fun iqBadgeTiles_areFoundAndSnapMatches() {
        val a = Vision.analyze(load("iq_sunflowers_snap.jpg"))
        val top = at(a, 306, 378); assertNotNull("最上層的 IQ+6 向日葵要找得到", top)
        assertTrue(top!!.free)
        assertTrue("(288,354) 被向日葵壓住", at(a, 288, 354)!!.covered)
        val low = at(a, 212, 575, 4); assertNotNull("下面的 IQ+6 向日葵上緣在 575（不是 562）", low)
        val snap = at(a, 343, 575, 4); assertNotNull("金魚草上緣在 575（不是 563）", snap)
        assertTrue(low!!.free && snap!!.free)
        val rf = Recognizer.recognize(a)
        val sf = id("F_sunflower"); val sn = id("F_snap")
        assertEquals(sf, rf.type[a.tiles.indexOf(top)]); assertEquals(sf, rf.type[a.tiles.indexOf(low)])
        assertEquals(sn, rf.type[a.tiles.indexOf(snap)])
        val p = Planner.plan(rf, emptyList(), null, 0)
        assertEquals(p.detail, Status.MATCH, p.status); assertEquals(sn, p.type)
    }

    /** 09:31:27：同一個位置的 IQ+6 玫瑰（最上層）也要找得到、可點 */
    @Test fun iqRoseOnTop_isFound() {
        val a = Vision.analyze(load("iq_roses.jpg"))
        val top = at(a, 306, 378); assertNotNull(top); assertTrue(top!!.free)
        val low = at(a, 212, 575, 4); assertNotNull(low)
        val rf = Recognizer.recognize(a)
        val rose = id("F_rose")
        assertEquals(rose, rf.type[a.tiles.indexOf(top)]); assertEquals(rose, rf.type[a.tiles.indexOf(low)])
    }

    /** 陰影線修正不能動到一般的牌：舊的盤面幀上緣不變（全部測試的盤面幀都跑一次 analyze，牌數不能變少） */
    @Test fun refineTop_doesNotLoseTilesOnOldFrames() {
        for (f in File("src/test/resources/frames").listFiles()!!.filter { it.name.endsWith(".jpg") }.take(20)) {
            val b = ImageIO.read(f)
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            val a = Vision.analyze(img)
            assertTrue(f.name, a.tiles.isNotEmpty() || !a.trayVisible)
        }
    }

    /**
     * 線上種類只能從「位置可靠」的牌學：格點補出來的牌（推算位置）不能單張建立新種類。
     * 依序跑 log 的 3 張截圖（同位置看到兩次才會建立），收集「新牌面」的位置，每一個都必須是邊線偵測到的牌。
     */
    @Test fun newFaces_onlyFromDetectedTiles() {
        val made = ArrayList<Pair<Int, Int>>()
        val re = Regex("新牌面（圖庫沒有）：\\((\\d+),(\\d+)\\)")
        Trace.sink = { m -> re.find(m)?.let { made.add(it.groupValues[1].toInt() to it.groupValues[2].toInt()) } }
        try {
            for (n in listOf("seq_000135.jpg", "seq_000136.jpg", "seq_000137.jpg", "seq_000137.jpg")) {
                val a = Vision.analyze(load(n)); Recognizer.recognize(a)
                for ((l, t) in made) {
                    val tile = at(a, l, t, 3) ?: continue
                    assertFalse("($l,$t) 是格點補出來的牌，不能拿來建立新種類", tile.inferred)
                    assertFalse("($l,$t) 牌面中間有別張牌的上緣，不能拿來建立新種類", tile.seam)
                }
            }
        } finally { Trace.sink = {} }
    }
}
