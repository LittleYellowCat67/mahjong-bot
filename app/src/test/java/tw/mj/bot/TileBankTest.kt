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
        assertTrue("$sure / $n", n > 20 && sure == n)
    }
}
