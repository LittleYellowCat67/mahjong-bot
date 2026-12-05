package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TileBankTest {
    @Before fun setUp() { Fixtures.bank() }

    @Test fun bankHasAllObservedGameTypes() {
        assertEquals(36, TileBank.bankClasses)
        val names = (0 until 36).map { TileBank.name(it) }.toSet()
        for (n in listOf("D1", "D9", "B1", "B9", "W1", "W3", "DR", "DG", "DW", "F_orchid", "F_iris", "F_lily", "F_calla"))
            assertTrue(n, n in names)
    }

    @Test fun distanceBasics() {
        val a = IntArray(Face.W * Face.H * 3) { (it * 7) % 251 }
        assertEquals(0f, TileBank.dist(a, a, null), 1e-6f)
        // 距離取 ±1 格對齊中的最小值：有圖案時可能小於逐格差，平坦牌面則恰好等於差值
        val flat = IntArray(a.size) { 100 }; val flat10 = IntArray(a.size) { 110 }
        assertEquals(10f, TileBank.dist(flat, flat10, null), 1e-3f)
        assertTrue(TileBank.dist(a, IntArray(a.size) { a[it] + 10 }, null) <= 10f)
    }

    /**
     * 線上種類不串接：A→B 相近（加入），B→C 相近但 C 離原型 A 太遠 → C 不會成為樣本。
     * （舊版每種保存 8 個「彼此相近」的樣本，種類會沿著相近樣本一路擴張，最後吞掉別的牌。）
     */
    @Test fun onlineClassesDoNotChain() {
        fun face(v: Int) = Face(IntArray(Face.W * Face.H * 3) { v }, null)
        val x = TileBank.addOnline(face(120))
        TileBank.rememberOnline(x, face(127))
        TileBank.rememberOnline(x, face(134))
        val r = TileBank.classify(face(134))
        assertEquals(x, r.cls)
        assertEquals("nearest sample must be 127, not 134 itself", 7f, r.d1, 0.5f)
    }

    /** 所有 fixture 中「可點」牌面的辨識都要是 SURE（這些都是內建圖庫已有的牌）。 */
    @Test fun freeFacesInFixturesAreSure() {
        var n = 0; var sure = 0
        for (name in listOf("114858_00034", "120654_00117", "182846_00212", "184916_00058", "190327_00013")) {
            Recognizer.reset()
            val a = Vision.analyze(Fixtures.img(name))
            val rf = Recognizer.recognize(a)
            for (i in a.tiles.indices) if (a.tiles[i].free) { n++; if (rf.rec[i]?.sure == true) sure++ }
        }
        // v2.2：偵測修正後這幾幀多看到 2 張可點牌，牌面被遊戲的「IQ+9」浮動文字（190327 (423,438)）或旁邊的陰影
        // （114858 (152,979)）弄髒，辨識為不確定（不會被當成確定、也不會配錯）。其餘全部確定。
        assertTrue("$sure / $n", n > 20 && sure >= n - 2)
    }

    /** v2.1：學到的新牌存檔後讀回，種類、樣本、遊戲確認的別名（存名稱）都要一樣；滿了要能騰出位置。 */
    @Test fun learnedTypesSurviveSaveAndLoad() {
        fun face(v: Int) = Face(IntArray(Face.W * Face.H * 3) { v }, null)
        val a = TileBank.addOnline(face(60))
        val b = TileBank.addOnline(face(200))
        TileBank.rememberOnline(a, face(64))
        val dw = Fixtures.cls("DW")
        TileBank.confirmSame(b, dw)
        // v2.5：只存遊戲確認過的線上種類（a 兩張一起消掉；b 有別名）。沒確認的不存，見 OnlineQuarantineTest
        TileBank.markVerified(a)
        val out = java.io.ByteArrayOutputStream()
        TileBank.saveOnline(out)
        assertTrue(!TileBank.onlineDirty)
        TileBank.resetOnline()
        assertEquals(0, TileBank.onlineClasses.toLong())
        val n = TileBank.loadOnline(java.io.ByteArrayInputStream(out.toByteArray()))
        assertEquals(2, n.toLong())
        assertEquals(a, TileBank.classify(face(63)).cls)
        assertEquals("別名讀回後仍指向白板", dw, TileBank.canonical(b))
        // 新增的種類編號不可和讀回的重複
        val c = TileBank.addOnline(face(120))
        assertTrue(c != a && c != b)
        // 滿了：丟掉沒有被確認、樣本最少的，新的仍然學得到
        TileBank.resetOnline()
        repeat(TileBank.MAX_ONLINE) { TileBank.addOnline(face(10 + it * 5)) }
        assertTrue(TileBank.addOnline(face(251)) >= 0)
        assertEquals(TileBank.MAX_ONLINE.toLong(), TileBank.onlineClasses.toLong())
    }
}
