package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * v2.5 D：執行中學到、但還沒被遊戲確認（兩張一起消掉）的線上種類只在這一關用：不存檔、換關丟掉。
 * 實機 log 185212 開始時已有 11 個上次留下的線上種類（device.txt：online=11），其中可能有裁錯的牌面。
 */
class OnlineQuarantineTest {
    @Before fun setUp() { Fixtures.bank() }

    private fun face(v: Int) = Face(IntArray(Face.W * Face.H * 3) { (it * 7 + v) % 256 }, null)

    @Test fun unverifiedClassesAreNotSavedAndDroppedOnLevelChange() {
        val a = TileBank.addOnline(face(1))
        val b = TileBank.addOnline(face(90))
        assertTrue(a >= TileBank.ONLINE_BASE && b >= TileBank.ONLINE_BASE)
        assertFalse(TileBank.isVerified(a))
        assertEquals(2, TileBank.unverifiedClasses)

        // 遊戲確認 a（兩張一起消掉）
        assertTrue(TileBank.markVerified(a))
        assertFalse("重複確認不算新的", TileBank.markVerified(a))
        assertTrue(TileBank.isVerified(a))

        // 存檔只含確認過的
        val out = ByteArrayOutputStream(); TileBank.saveOnline(out)
        TileBank.resetOnline()
        assertEquals(1, TileBank.loadOnline(ByteArrayInputStream(out.toByteArray())))
        assertTrue("讀回來的視為確認過", TileBank.isVerified(a))

        // 換關：沒確認的丟掉
        val c = TileBank.addOnline(face(150))
        assertEquals(1, TileBank.dropUnverified())
        assertEquals(1, TileBank.onlineClasses)
        assertFalse(TileBank.isVerified(c))
    }

    @Test fun builtInClassesAreAlwaysVerified() {
        assertTrue(TileBank.isVerified(Fixtures.cls("D1")))
        assertFalse("內建種類不需要確認", TileBank.markVerified(Fixtures.cls("D1")))
    }
}
