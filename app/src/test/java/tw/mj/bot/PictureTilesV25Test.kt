package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * v2.5：2026-12-05 Lv.6 的企鵝圖片牌（log 185212）。v2.4 在實機上 4 張企鵝整局都是「不確定」、從來沒點：
 *  1. 藍天、淺藍框加上金色飾邊被當成「IQ 加分緞帶」→ 牌面右上角被遮掉 → 同一畫面湊不出完整牌面當原型，聚不成一種；
 *  2. 左下那張的金色內框被「彩色圖片框」後備偵測當成第二張牌 (32,974)，還判成壓住真正的企鵝 (23,955)。
 * 企鵝壓住／夾住的牌因此一直拿不到；用這關版面模擬：企鵝認不得 → 60 局 0 過關（實機也是每次第 7 對左右就死）。
 */
class PictureTilesV25Test {
    private val penguins = listOf(250 to 470, 96 to 739, 23 to 955)

    private fun at(a: Analysis, l: Int, t: Int): Tile? = a.tiles.firstOrNull { abs(it.l - l) <= 6 && abs(it.t - t) <= 6 }

    @Test fun penguinsAreNotIqBadges() {
        for (name in listOf("185212_000103", "185212_000122")) {
            val r = Fixtures.run(name)
            for ((l, t) in penguins) {
                val p = at(r.a, l, t) ?: error("$name: 企鵝 ($l,$t) 沒找到")
                assertFalse("$name ($l,$t) 不是 IQ 緞帶", p.badge)
                assertTrue("$name ($l,$t) 應有完整牌面", p.face?.full == true)
            }
        }
    }

    @Test fun freePenguinsClusterIntoOneKindAndArePlayable() {
        val r = Fixtures.run("185212_000103")
        val idx = penguins.map { (l, t) -> r.a.tiles.indexOf(at(r.a, l, t)) }
        val types = idx.map { r.rf.type[it] }.toSet()
        assertEquals("3 張可點的企鵝應是同一種：$types", 1, types.size)
        assertTrue("企鵝是線上種類（圖庫沒有）", types.first() >= TileBank.ONLINE_BASE)
        assertTrue("企鵝都可點", idx.all { r.a.tiles[it].free })
        // 開局就有企鵝可以成對拿
        assertTrue(r.plan.detail, r.plan.detail.contains(TileBank.name(types.first()) + "對"))
    }

    @Test fun goldenInnerFrameIsNotASecondTile() {
        val r = Fixtures.run("185212_000122")
        assertNull("(32,974) 是企鵝的金色內框，不是另一張牌", r.a.tiles.firstOrNull { abs(it.l - 32) <= 4 && abs(it.t - 974) <= 4 })
        val p = at(r.a, 23, 955)!!
        assertTrue("真正的企鵝 (23,955) 沒有被壓住", p.free)
    }

    /**
     * #119（第一次嘗試的死局前一步）：托盤 [海芋, 鳶尾]，v2.4 放入八條 → 托盤 3 張單牌、沒有牌能配 → 重開。
     * v2.5：企鵝認得了，可以成對拿；放入任何單牌都會變成三單牌死局，這些候選被排除。
     */
    @Test fun deathStepNowTakesPenguinPairInsteadOfThirdSingle() {
        val r = Fixtures.run("185212_000119")
        val p = r.plan
        assertEquals(p.why, Status.PAIR, p.status)
        assertTrue("點的是企鵝：${p.tile}", penguins.any { (l, t) -> abs(p.tile!!.l - l) <= 6 && abs(p.tile.t - t) <= 6 })
        assertTrue("八條（v2.4 的選擇）被列為三單牌高風險：${p.avoided}", p.avoided.contains("B8 三單牌高風險"))
    }
}
