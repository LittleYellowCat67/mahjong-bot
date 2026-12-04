package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1：2026-12-04 08:37 匯出的 log（session 08:04–08:29）中的畫面。
 * v2.0 在 624、639、738 判成沒有安全的步（假死局）；676 是真的死局（托盤 3 張單牌、可點的都配不上）。
 */
class RoundTwoRegressionTest {
    @Test fun trayDwReadFromTray() {
        // 托盤第一格的白板：v2.0 托盤切圖會跨過 4 px 的間隙 → 距離 28、不確定
        val r = Fixtures.run("083726_00622")
        assertTrue("托盤 ${r.rf.tray}", r.rf.tray.isNotEmpty() && r.rf.tray[0].sure && TileBank.name(r.rf.tray[0].cls) == "DW")
    }

    @Test fun falseDeadBoardsNowHaveMoves() {
        for ((f, ty) in listOf("083726_00624" to "DW", "083726_00639" to "D9", "083726_00738" to "F_chrys")) {
            val r = Fixtures.run(f)
            assertEquals("$f ${r.plan.why}", Status.MATCH, r.plan.status)
            assertEquals(f, ty, TileBank.name(r.plan.type))
            assertTrue("$f 選的牌必須可點", r.plan.tile!!.free)
        }
    }

    @Test fun genuineDeadBoardUsesOverflowForRevive() {
        val r = Fixtures.run("083726_00676")
        assertEquals(r.plan.why, Status.NO_SAFE_MOVE, r.plan.status)
        val t = Planner.overflowPick(r.rf, emptyList())
        assertNotNull("確認死局時有一張可點的牌可以故意放滿托盤", t)
        assertTrue(t!!.free)
    }

    @Test fun memoryPlannerFallsBackWithoutView() {
        val r = Fixtures.run("083726_00639")
        val p = Planner.planWithMemory(r.rf, emptyList(), null, 0, null, 1L)
        assertEquals(r.plan.status, p.status)
        assertEquals(r.plan.tile!!.l.toLong(), p.tile!!.l.toLong())
        assertNotEquals(Status.NO_SAFE_MOVE, p.status)
    }
}
