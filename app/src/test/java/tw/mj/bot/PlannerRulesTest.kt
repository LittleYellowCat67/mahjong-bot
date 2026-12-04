package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 規劃器的規則測試（不用截圖，直接建構盤面）。重點是「沒有步可走」的四種情況必須分開：
 * 規則上的死局、搜尋上限、資訊不確定、規劃失敗——只有第一種可以導致重開。
 */
class PlannerRulesTest {
    @Before fun setUp() { Fixtures.bank() }

    private val unit = 106f
    private fun face() = Face(IntArray(Face.W * Face.H * 3) { 200 }, null)

    /** 一張互不相鄰、沒有被壓住的牌，位置用格子編號區分。 */
    private fun tile(k: Int, cover: List<Int> = emptyList(), coverUnknown: Boolean = false): Tile {
        val l = 20 + (k % 4) * 170; val t = 300 + (k / 4) * 170
        return Tile(l, t, l + (unit * 1.18f).toInt(), t + (unit * 1.4f).toInt(), false, false).also {
            it.coverers.addAll(cover); it.covered = cover.isNotEmpty() || coverUnknown; it.coverUnknown = coverUnknown; it.face = face()
        }
    }

    private fun sure(c: Int) = TileBank.Recog(c, 3f, -1, 40f, TileBank.Conf.SURE)
    /** 不確定的辨識；top = 最接近的兩種（Recognizer 實際會填前 4 名），最後手段的可能性判斷用它 */
    private fun weak(c: Int, second: Int = -1) = TileBank.Recog(c, 21f, second, 23f, TileBank.Conf.WEAK,
        listOf(c to 21f) + if (second >= 0) listOf(second to 23f) else emptyList())

    /** types: 每張牌的種類（>=0 確定；null = 不確定，用 weak 的最佳猜測 [guess]） */
    private fun frame(tiles: List<Tile>, recs: List<TileBank.Recog>, tray: List<TileBank.Recog>): RecFrame {
        val a = Analysis(720, 1600, unit, tiles, emptyList())
        val type = IntArray(tiles.size) { if (recs[it].sure) recs[it].cls else -1 }
        return RecFrame(a, recs.toTypedArray(), type, BooleanArray(tiles.size) { tiles[it].covered }, tray)
    }

    private fun plan(rf: RecFrame, rechecks: Int = 0, model: List<Int>? = null) = Planner.plan(rf, emptyList(), model, rechecks)

    @Test fun trayFullAllKnownNoneMatches_isNoSafeMove() {
        val p = plan(frame(listOf(tile(0), tile(1)), listOf(sure(4), sure(5)), listOf(sure(1), sure(2), sure(3))))
        assertEquals(Status.NO_SAFE_MOVE, p.status)
        assertNull(p.tile)
    }

    @Test fun trayFullButOneMatches_isMatch() {
        val p = plan(frame(listOf(tile(0), tile(1)), listOf(sure(4), sure(2)), listOf(sure(1), sure(2), sure(3))))
        assertEquals(Status.MATCH, p.status); assertEquals(2, p.type)
    }

    /** 托盤還有空間時，永遠有不輸的步：絕不能回報死局。 */
    @Test fun trayWithRoomIsNeverDead() {
        val p = plan(frame(listOf(tile(0), tile(1)), listOf(sure(4), sure(5)), listOf(sure(1), sure(2))))
        assertEquals(Status.PLACE, p.status)
    }

    /** 可點的牌辨識不確定：先重新辨識兩次，之後（托盤 ≤2）安全地探測，而不是重開。 */
    @Test fun uncertainFreeTile_rechecksThenProbesSafely() {
        val rf = frame(listOf(tile(0)), listOf(weak(7)), listOf(sure(1), sure(2)))
        assertEquals(Status.RECHECK, plan(rf, 0).status)
        assertEquals(Status.RECHECK, plan(rf, 1).status)
        val p = plan(rf, 2)
        assertEquals(Status.PROBE, p.status)
        assertEquals(-1, p.type)
    }

    /** 托盤已 3 張：不確定的牌若「可能」是托盤中的種類，點它不會比重開更差；完全不像就判為沒有安全的步。 */
    @Test fun trayFullUncertainTile_lastResortOnlyIfPlausible() {
        val tray = listOf(sure(1), sure(2), sure(3))
        val plausible = plan(frame(listOf(tile(0)), listOf(weak(9, second = 2)), tray), Planner.RECHECKS_BEFORE_PROBE)
        assertEquals(Status.PROBE, plausible.status)
        val implausible = plan(frame(listOf(tile(0)), listOf(weak(9, second = 8)), tray), Planner.RECHECKS_BEFORE_PROBE)
        assertEquals(Status.NO_SAFE_MOVE, implausible.status)
    }

    /** 托盤滿 3 張且其中有看不清的格子：它可能和可點的牌同種，先重新辨識托盤。 */
    @Test fun unreadableTraySlot_rechecksBeforeGivingUp() {
        val p = plan(frame(listOf(tile(0)), listOf(sure(4)), listOf(sure(1), weak(2), sure(3))))
        assertEquals(Status.RECHECK, p.status)
    }

    @Test fun trayModelReconciliation() {
        val vis = listOf(sure(1), weak(2), sure(3))
        val agree = Planner.readTray(vis, listOf(1, 2, 3))
        assertEquals(listOf(1, 2, 3), agree.types); assertEquals(0, agree.unknown)
        val conflict = Planner.readTray(vis, listOf(1, 5, 4))
        assertEquals(listOf(1, -1, 3), conflict.types)
        val sizeDiff = Planner.readTray(vis, listOf(1, 2))
        assertEquals(1, sizeDiff.unknown)
    }

    /** 壓在上面的牌偵測不到時，不能假設它會被拿掉 → 下面那張永遠不會被模擬成可點。 */
    @Test fun tileUnderUndetectedCoverIsNeverPlayed() {
        val tiles = listOf(tile(0, coverUnknown = true), tile(1))
        val p = plan(frame(tiles, listOf(sure(2), sure(5)), listOf(sure(1), sure(2), sure(3))))
        assertEquals(Status.NO_SAFE_MOVE, p.status)
    }

    /** 拿掉壓在上面的牌會讓下面的牌可點：規劃器應先放上面那張，下一步再用下面的牌配托盤。 */
    @Test fun revealIsSimulated() {
        val tiles = listOf(tile(0, cover = listOf(1)), tile(1))
        val p = plan(frame(tiles, listOf(sure(2), sure(6)), listOf(sure(2))))
        assertEquals(Status.PLACE, p.status)
        assertEquals(6, p.type)
    }

    /**
     * 外觀不同、遊戲上相同：線上學到的新牌面 X 被遊戲證實和內建種類 Y 一起消除後，之後一律視為 Y。
     * 只有遊戲本身的回饋可以合併；兩個內建種類不會因單次回饋合併。
     */
    @Test fun onlyGameFeedbackMergesTypes() {
        val x = TileBank.addOnline(face())
        val y = Fixtures.cls("D5")
        assertNotEquals(y, TileBank.canonical(x))
        assertFalse(TileBank.confirmSame(Fixtures.cls("D4"), y))
        assertNotEquals(Fixtures.cls("D4"), TileBank.canonical(y))
        assertTrue(TileBank.confirmSame(x, y))
        assertEquals(y, TileBank.canonical(x))
        val p = plan(frame(listOf(tile(0)), listOf(sure(TileBank.canonical(x))), listOf(sure(y), sure(1), sure(2))))
        assertEquals(Status.MATCH, p.status)
    }

    /** 大量重複牌面／大盤面：搜尋要在預算內結束，且永遠回傳一步（搜尋上限絕不等於死局）。 */
    @Test fun largeBoardStaysWithinBudget() {
        val tiles = (0 until 40).map { tile(it) }
        val recs = (0 until 40).map { sure(it % 13) }
        val t0 = System.currentTimeMillis()
        val p = plan(frame(tiles, recs, listOf(sure(20), sure(21))))
        val ms = System.currentTimeMillis() - t0
        assertTrue(p.isTap)
        assertTrue("took ${ms}ms", ms < 1500)
        assertTrue("nodes ${p.nodes}", p.nodes <= 200_001)
    }
}
