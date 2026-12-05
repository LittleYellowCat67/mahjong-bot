package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v2.5 交接任務書的五項測試要求（第 5 項 = 既有 LatticeScanTest 全部通過，見整套測試）：
 *  1. 幾何相同、牌面不同 → 不是 SAME_DEAL，也不套用死亡分支（含實機截圖）
 *  2. 同一副牌兩次嘗試：第一次確認死局後，第二次在同一個分岔改選另一個安全候選
 *  3. 低信心、托盤不一致、失敗的點擊不寫入永久死局
 *  4. 經驗介入後仍遵守「托盤 3 張單牌時不點第 4 張不同的牌」
 */
class ExperienceTest {
    @Before fun setUp() { Fixtures.bank() }

    private val unit = 106f
    private fun face() = Face(IntArray(Face.W * Face.H * 3) { 200 }, null)
    private fun tile(k: Int, cover: List<Int> = emptyList()): Tile {
        val l = 20 + (k % 4) * 170; val t = 300 + (k / 4) * 170
        return Tile(l, t, l + (unit * 1.18f).toInt(), t + (unit * 1.4f).toInt(), false, false).also {
            it.coverers.addAll(cover); it.covered = cover.isNotEmpty(); it.face = face()
        }
    }
    private fun sure(c: Int) = TileBank.Recog(c, 3f, -1, 40f, TileBank.Conf.SURE)
    private fun frame(tiles: List<Tile>, types: List<Int>, tray: List<Int>): RecFrame {
        val a = Analysis(720, 1600, unit, tiles, emptyList())
        val recs = types.map { if (it >= 0) sure(it) else null }
        return RecFrame(a, recs.toTypedArray(), types.toIntArray(), BooleanArray(tiles.size) { tiles[it].covered }, tray.map { sure(it) })
    }
    private fun fp(types: List<Int>, n: Int = types.size) = DealFingerprint(720, 1600, 4, "2.5", unit,
        IntArray(n) { 20 + (it % 4) * 170 }, IntArray(n) { 300 + (it / 4) * 170 }, types.toIntArray())

    // ---- 1. 牌局身分

    @Test fun sameGeometryDifferentFacesIsNotSameDeal() {
        val a = fp(List(16) { it % 8 })
        val b = fp(List(16) { (it * 3 + 1) % 8 })
        val v = DealIdentity.compare(a, b)
        assertEquals(v.toString(), DealMatch.SAME_GEOMETRY_ONLY, v.match)
        assertEquals(DealMatch.SAME_DEAL, DealIdentity.compare(a, fp(List(16) { it % 8 })).match)
        // 位置不同 → 新牌局
        val moved = DealFingerprint(720, 1600, 4, "2.5", unit, IntArray(16) { 40 + (it % 4) * 150 }, IntArray(16) { 300 + (it / 4) * 170 }, IntArray(16) { it % 8 })
        assertEquals(DealMatch.NEW_OR_UNCERTAIN, DealIdentity.compare(a, moved).match)
        // 可比較的牌太少（大多不確定）→ 不下「同一副」的結論
        val fewA = fp(List(16) { if (it < 5) it else -1 }); val fewB = fp(List(16) { if (it < 5) it else -1 })
        assertEquals(DealMatch.SAME_GEOMETRY_ONLY, DealIdentity.compare(fewA, fewB).match)
    }

    /** 實機：Lv.6 第 1、2 次開局（185212 #103、#122）位置相同、牌種重新洗過 → 不剪枝 */
    @Test fun realRestartIsSameGeometryOnlyAndNeverPrunes() {
        val r1 = Fixtures.run("185212_000103")
        val fp1 = DealIdentity.of(r1.a, r1.rf)
        val r2 = Fixtures.run("185212_000122")
        // Fixtures.run 會重設線上種類：企鵝在兩幀各自建成 N0，編號一致
        val fp2 = DealIdentity.of(r2.a, r2.rf)
        val v = DealIdentity.compare(fp1, fp2)
        assertEquals(v.toString(), DealMatch.SAME_GEOMETRY_ONLY, v.match)
        assertTrue("位置幾乎全部對得上：${v.geo}", v.geo >= 0.9f)
        assertTrue("牌種一致率低（重新洗牌）：$v", v.agree < 0.5f * v.compared)

        // 經驗圖：第一次嘗試在某狀態確認死局；第二次（只是同版面）不得套用
        val e = Experience()
        e.startAttempt(fp1)
        val s0 = Experience.key(emptyList(), emptyList(), 4)
        e.recordTap(s0, 7, intArrayOf(8, 9), true)
        val s1 = Experience.key(listOf(7), listOf(3), 4)
        assertNotNull(e.confirmDead(s1, true))
        assertEquals(1, e.deadEdgeCount)
        val v2 = e.startAttempt(fp2)
        assertEquals(DealMatch.SAME_GEOMETRY_ONLY, v2.match)
        assertFalse(e.active)
        assertTrue("同版面不同牌局：不排除任何候選", e.deadActions(s0).isEmpty())
        assertEquals("換了牌局，舊的死邊清掉", 0, e.deadEdgeCount)
    }

    // ---- 2. 同一副牌：第二次在同一個分岔改走別條

    /**
     * 托盤 [1,2]；可點 X(10) 和 Y(11)。X 壓著一張牌，一般規劃偏好 X（會露出牌）。
     * 第一次嘗試：點 X → 托盤 [1,2,10]，沒有牌能配 → 兩次確認死局 → 往回推：X 那一步還有 Y 可選 → 記成死邊。
     * 第二次嘗試（同一副牌）：同一個盤面，X 被排除 → 改點 Y。
     */
    @Test fun sameDealSecondAttemptTakesTheOtherBranch() {
        val tiles = listOf(tile(0), tile(1), tile(4, listOf(0)), tile(8))
        val types = listOf(10, 11, 12, 13)
        val rf = frame(tiles, types, listOf(1, 2))
        Planner.deadAware = false            // 只看經驗圖的效果（三單牌風險另有測試）
        try {
            val first = Planner.plan(rf, emptyList(), listOf(1, 2), 0)
            assertEquals("一般規劃選 X", 0, rf.a.tiles.indexOf(first.tile))

            val e = Experience()
            val deal = List(20) { (it * 5) % 13 }          // 開局 20 張的牌種（16 張以上都認得才可能判成同一副）
            val dealFp = fp(deal)
            e.startAttempt(dealFp)
            val ids = intArrayOf(100, 101, 102, 103)          // 版面記憶的位置編號
            val s0 = Experience.key(listOf(50, 51), listOf(1, 2), 4)
            e.recordTap(s0, ids[0], first.candidates.filter { it != 0 }.map { ids[it] }.toIntArray(), true)
            val sDead = Experience.key(listOf(50, 51, 100), listOf(1, 2, 10), 4)
            val credit = e.confirmDead(sDead, true)!!
            assertEquals(s0, credit.edgeState); assertEquals(100, credit.edgeAction)

            // 第二次：同一副牌
            val v = e.startAttempt(fp(deal))
            assertEquals(DealMatch.SAME_DEAL, v.match)
            assertEquals(2, e.attempt)
            val dead = e.deadActions(s0)
            assertEquals(setOf(100), dead)
            val guide = PlanGuide { i -> if (ids[i] in dead) "已知失敗分支" else null }
            val second = Planner.plan(rf, emptyList(), listOf(1, 2), 0, guide = guide)
            assertEquals("改點 Y", 1, rf.a.tiles.indexOf(second.tile))
            assertTrue(second.avoided, second.avoided.contains("已知失敗分支"))
            assertTrue(second.detail.contains("排除的候選"))
        } finally { Planner.deadAware = true }
    }

    /** 往回推只標記最近一個還有別的選擇的分岔，不把整條路都判錯 */
    @Test fun backwardCreditStopsAtNearestRealBranch() {
        val e = Experience()
        e.startAttempt(fp(List(10) { it }))
        val s = LongArray(5) { it * 1000L + 1 }
        e.recordTap(s[0], 1, intArrayOf(2, 3), true)      // 有別的選擇
        e.recordTap(s[1], 4, intArrayOf(5), true)         // 有別的選擇 ← 應該是這裡
        e.recordTap(s[2], 6, intArrayOf(), true)          // 必經
        e.recordTap(s[3], 7, intArrayOf(), true)          // 必經
        val c = e.confirmDead(s[4], true)!!
        assertEquals(s[1], c.edgeState); assertEquals(4, c.edgeAction); assertEquals(2, c.forcedSteps)
        assertEquals("只有一條死邊", 1, e.deadEdgeCount)
        assertEquals("死局本身 + 兩個必經狀態", 3, e.deadStateCount)
    }

    // ---- 3. 低信心不寫入

    @Test fun lowConfidenceNeverBecomesPermanentDeadState() {
        val e = Experience()
        e.startAttempt(fp(List(10) { it }))
        val s0 = 11L; val s1 = 22L; val s2 = 33L
        // 托盤不一致、或可點的牌不確定 → confirmDead 不寫
        e.recordTap(s0, 1, intArrayOf(2), true)
        assertNull(e.confirmDead(s1, confident = false))
        assertEquals(0, e.deadStateCount); assertEquals(0, e.deadEdgeCount)

        // 中間有低信心的一步：只記死局本身，不往前推
        e.recordTap(s1, 3, intArrayOf(4), false)
        val c = e.confirmDead(s2, true)!!
        assertNull(c.edgeState)
        assertEquals(0, e.deadEdgeCount)

        // 點擊沒反應（盤面沒變）不寫進軌跡；結果和預期不同 → 低信心；探測不確定的牌 → 低信心；托盤不一致 → 低信心
        assertNull(ExperiencePolicy.record(ExperiencePolicy.TapOutcome.NO_RESPONSE, Status.PLACE, true, true))
        assertEquals(false, ExperiencePolicy.record(ExperiencePolicy.TapOutcome.UNEXPECTED, Status.MATCH, true, true))
        assertEquals(false, ExperiencePolicy.record(ExperiencePolicy.TapOutcome.SUCCESS, Status.PROBE, true, true))
        assertEquals(false, ExperiencePolicy.record(ExperiencePolicy.TapOutcome.SUCCESS, Status.PLACE, false, true))
        assertEquals(true, ExperiencePolicy.record(ExperiencePolicy.TapOutcome.SUCCESS, Status.PLACE, true, true))
        assertNull("版面記憶停用（Revive 之後）不寫", ExperiencePolicy.record(ExperiencePolicy.TapOutcome.SUCCESS, Status.PLACE, true, false))

        // 死局本身的信心：托盤要和記錄一致；不一致時要多看一次
        val rf = frame(listOf(tile(0), tile(1)), listOf(4, 5), listOf(1, 2, 3))
        val byModel = Planner.plan(rf, emptyList(), listOf(1, 2, 3), 0)
        assertEquals(Status.NO_SAFE_MOVE, byModel.status)
        assertTrue(ExperiencePolicy.deadConfident(byModel, rf, 2, true))
        assertFalse("只看一次不夠", ExperiencePolicy.deadConfident(byModel, rf, 1, true))
        val byScreen = Planner.plan(rf, emptyList(), listOf(1, 2, 7), 0)     // 記錄和畫面不一致
        assertFalse(byScreen.trayConfident)
        assertFalse(ExperiencePolicy.deadConfident(byScreen, rf, 2, true))
        assertEquals(3, ExperiencePolicy.deadStreakNeeded(byScreen))
        assertEquals(2, ExperiencePolicy.deadStreakNeeded(byModel))
    }

    // ---- 4. 第 4 張不同的牌

    @Test fun experienceNeverForcesAFourthDifferentTile() {
        // 托盤 3 張單牌；只有 (1) 能配；經驗圖把它也標成死邊 → 仍然配（不會改點會塞滿托盤的牌）
        val rf = frame(listOf(tile(0), tile(1), tile(2)), listOf(1, 8, 9), listOf(1, 2, 3))
        val all = PlanGuide { "已知失敗分支" }
        val p = Planner.plan(rf, emptyList(), listOf(1, 2, 3), 0, guide = all)
        assertEquals(Status.MATCH, p.status); assertEquals(1, p.type)
        // 沒有能配的牌：不點（NO_SAFE_MOVE），經驗圖不會讓它點第 4 張
        val rf2 = frame(listOf(tile(0), tile(1)), listOf(8, 9), listOf(1, 2, 3))
        val p2 = Planner.plan(rf2, emptyList(), listOf(1, 2, 3), 0, guide = all)
        assertEquals(Status.NO_SAFE_MOVE, p2.status); assertNull(p2.tile)
        // 版面記憶抽樣也一樣
        val p3 = Planner.planWithMemory(rf2, emptyList(), listOf(1, 2, 3), 0, null, 1L, guide = all)
        assertNull(p3.tile)
    }

    /** v2.5 C：放了會變成三單牌、而且沒有已知的牌能配 → 有別的選擇時不放 */
    @Test fun threeSinglesRiskAvoidedWhenAlternativeExists() {
        // 托盤 [1,2]。A(5)：放了之後沒有牌能配。B(6)：壓著一張「1」，放了 B 之後「1」露出來可以配。
        val tiles = listOf(tile(0), tile(1), tile(5, listOf(1)), tile(9))
        val types = listOf(5, 6, 1, 7)
        val p = Planner.plan(frame(tiles, types, listOf(1, 2)), emptyList(), listOf(1, 2), 0)
        assertEquals("放 B（之後能配托盤的 1）", 1, tiles.indexOf(p.tile))
        assertTrue(p.avoided, p.avoided.contains("三單牌高風險"))
        assertNotEquals(0, tiles.indexOf(p.tile))
    }
}
