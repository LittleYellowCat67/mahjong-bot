package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1：2026-12-04 08:37 匯出的 log（session 08:04–08:29）中的畫面。
 * v2.0 在 624、639、738 判成沒有安全的步（假死局）。676 原本以為是真的死局，v2.2 查出也是假死局（偵測漏牌）。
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

    /**
     * v2.2 更正：676 原本被當成「真的死局」，其實是偵測漏掉了菊花 (164,596)（上緣在陰影裡）。
     * 它右邊被鳶尾疊到約 0.2u，但依立體格點，鳶尾在右一欄、下半列、高 3 層——不在菊花上面，所以菊花可點，
     * 可以和托盤裡的菊花配對。v2.1 在這裡按了「最後手段」→ Out of space → 重開。
     */
    @Test fun falseDeadBoard676HadAFreeChrysanthemum() {
        val r = Fixtures.run("083726_00676")
        assertEquals(r.plan.why, Status.MATCH, r.plan.status)
        assertEquals("F_chrys", TileBank.name(r.plan.type))
        val t = r.plan.tile!!
        assertTrue("選的是 (164,596) 的菊花：$t", kotlin.math.abs(t.l - 164) <= 6 && kotlin.math.abs(t.t - 596) <= 6 && t.free)
    }

    @Test fun genuineDeadBoardUsesOverflowForRevive() {
        val r = Fixtures.run("113614_00092")
        val p = Planner.plan(r.rf, emptyList(), null, Planner.RECHECKS_BEFORE_PROBE + 2)
        assertEquals(p.why, Status.NO_SAFE_MOVE, p.status)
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
