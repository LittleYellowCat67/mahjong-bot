package tw.mj.bot

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.2「IQ+N」加分牌：牌面右上角的藍底黃字緞帶。
 * 辨識時遮掉緞帶，和一般的同種牌比得起來；能不能真的一起消去由 bot 在遊戲裡自動測試（BotService），結果存在設定。
 */
class IqBadgeTest {
    @After fun reset() { IqBadge.same = null }

    /** 083726 #676 (246,858) 藍鈴花有「IQ+9」緞帶：v2.1 距離 > 18 → 不確定；遮掉後確定是藍鈴花。 */
    @Test fun badgeTileRecognizedAsItsFace() {
        val r = Fixtures.run("083726_00676")
        val i = Fixtures.tileAt(r.a, 246, 858)
        assertTrue("應偵測到緞帶", r.a.tiles[i].badge)
        assertTrue(r.rf.rec[i]!!.sure)
        assertEquals("F_bluebell", TileBank.name(r.rf.type[i]))
    }

    /** 190327 #13 (423,438) 金魚草有緞帶（v2.1 以為是浮動文字）：遮掉後確定是金魚草。 */
    @Test fun badgeOnSnapdragon() {
        val r = Fixtures.run("190327_00013")
        val i = Fixtures.tileAt(r.a, 423, 438)
        assertTrue(r.a.tiles[i].badge)
        assertEquals("F_snap", TileBank.name(r.rf.type[i]))
        assertTrue(r.rf.rec[i]!!.sure)
    }

    /** 藍色的花（鳶尾、蘭花、風信子）不是緞帶：只有藍色、沒有黃字。 */
    @Test fun blueFlowersAreNotBadges() {
        val r = Fixtures.run("083726_00676")
        val orchid = r.a.tiles[Fixtures.tileAt(r.a, 258, 636)]
        assertFalse(orchid.badge)
        // 畫面上有兩張加分藍鈴花（另一張在左下角）。v2.2 前緞帶把上緣切成兩半，左下那張整張偵測不到
        assertEquals(2, r.a.tiles.count { it.badge })
    }

    /** 自動測試結論是「不能消」時，加分牌當成另一種：不會和一般的同種牌配對。 */
    @Test fun refutedBadgeBecomesSeparateType() {
        IqBadge.same = false
        val r = Fixtures.run("083726_00676")
        val i = Fixtures.tileAt(r.a, 246, 858)
        assertTrue(IqBadge.isVariant(r.rf.type[i]))
        assertEquals("F_bluebell+IQ", TileBank.name(r.rf.type[i]))
        assertNotEquals(Fixtures.cls("F_bluebell"), r.rf.type[i])
    }

    @Test fun prefRoundTrip() {
        for (v in listOf(null, true, false)) {
            IqBadge.same = v
            val p = IqBadge.toPref()
            IqBadge.same = null
            IqBadge.fromPref(p)
            assertEquals(v, IqBadge.same)
        }
    }
}
