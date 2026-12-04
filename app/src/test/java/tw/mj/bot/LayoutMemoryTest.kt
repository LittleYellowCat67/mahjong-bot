package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.1 版面記憶：用合成盤面驗證「點了誰、露出誰」的記錄與跨嘗試沿用。 */
class LayoutMemoryTest {
    private val u = 106f
    private fun tile(l: Int, t: Int) = Tile(l, t, l + 124, t + 148)
    /** 兩行各 5 張（間距 1.23u）；第一行第 3 張下面壓著一張（只有拿掉上面那張才看得到） */
    private fun row(y: Int) = (0 until 5).map { tile(40 + (it * 1.23f * u).toInt(), y) } + (0 until 5).map { tile(40 + (it * 1.23f * u).toInt(), y + 300) }
    private fun frame(tiles: List<Tile>) = Analysis(720, 1600, u, tiles, emptyList())

    @Test fun learnsHiddenTileAndUsesItNextAttempt() {
        val m = LayoutMemory()
        // 第一次嘗試：5 張；點中間那張後，同位置下面露出一張
        val f0 = row(600)
        m.startAttempt(frame(f0))
        assertNull("第一次嘗試沒有額外資訊", m.view(frame(f0)).also { })
        val f1 = row(600).filterIndexed { i, _ -> i != 2 } + listOf(tile(f0[2].l, 600))
        m.observe(frame(f1), f0[2], true)
        assertEquals(11, m.entries.size.toLong())
        val below = m.entries.indexOfFirst { it.depth == 1 }
        assertTrue("露出的牌記為 depth 1", below >= 0)
        assertTrue("被拿掉的那張擋住它", m.entries[below].above.isNotEmpty())

        // 第二次嘗試：開局位置相同 → 沿用；看不到的那張以「被壓住」加入規劃
        val g0 = row(600)
        val a = frame(g0)
        val note = m.startAttempt(a)
        assertTrue(note, note.contains("第 2 次"))
        val v = m.view(a)
        assertNotNull(v)
        assertEquals(10, v!!.visible.toLong())
        assertEquals(11, v.tiles.size.toLong())
        val h = v.tiles[10]
        assertTrue(h.covered && !h.free)
        assertEquals("壓住它的是畫面上的中間那張", listOf(2), h.coverers.toList())
    }

    @Test fun differentLayoutResets() {
        val m = LayoutMemory()
        m.startAttempt(frame(row(600)))
        val note = m.startAttempt(frame(row(1200)))
        assertTrue(note, note.contains("清除"))
        assertNull(m.view(frame(row(1200))))
    }

    @Test fun suspendStopsUsingMemory() {
        val m = LayoutMemory()
        val f0 = row(600)
        m.startAttempt(frame(f0))
        m.observe(frame(row(600).filterIndexed { i, _ -> i != 2 } + listOf(tile(f0[2].l, 600))), f0[2], true)
        val a = frame(row(600))
        m.startAttempt(a)
        assertNotNull(m.view(a))
        m.suspend()
        assertNull("Revive 之後停用", m.view(a))
    }
}
