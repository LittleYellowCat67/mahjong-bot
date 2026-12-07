package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.32: control bar auto-hide rules (acceptance items 5–7 of the 12/07 request) */
class BarStateTest {
    @Test fun hidesAfterFiveSecondsWithoutTouch() {
        val b = BarState(); b.start(0)
        assertFalse(b.tick(4_999))
        assertTrue(b.tick(5_000))
        assertEquals(BarState.Mode.HIDDEN, b.mode)
        assertFalse("hides only once", b.tick(6_000))
    }

    @Test fun firstTouchOnlyRevealsSecondTouchOperates() {
        val b = BarState(); b.start(0); b.tick(5_000)
        // first touch: reveal, the whole gesture is swallowed (nothing under the finger fires)
        assertEquals(BarState.Touch.REVEAL, b.onDown(10_000))
        assertEquals(BarState.Touch.SWALLOW, b.onMove(10_050))
        assertEquals(BarState.Touch.SWALLOW, b.onUp(10_100))
        assertEquals(BarState.Mode.SHOWN, b.mode)
        // second touch (after the guard): goes to the controls
        assertEquals(BarState.Touch.PASS, b.onDown(10_600))
        assertEquals(BarState.Touch.PASS, b.onUp(10_650))
    }

    @Test fun fastDoubleTapDoesNotFireAControl() {
        val b = BarState(); b.start(0); b.tick(5_000)
        assertEquals(BarState.Touch.REVEAL, b.onDown(20_000)); b.onUp(20_060)
        // a reflexive second tap 150 ms later lands on the freshly shown bar: swallowed
        assertEquals(BarState.Touch.SWALLOW, b.onDown(20_150)); assertEquals(BarState.Touch.SWALLOW, b.onUp(20_200))
        assertEquals(BarState.Touch.PASS, b.onDown(20_500))
    }

    @Test fun touchRestartsTheIdleTime() {
        val b = BarState(); b.start(0)
        assertEquals(BarState.Touch.PASS, b.onDown(3_000)); b.onUp(3_100)
        assertFalse(b.tick(7_000))           // 3.9 s after the last touch
        assertTrue(b.tick(8_100))
        b.onDown(9_000); b.onUp(9_050)        // reveal
        b.onAction(12_000)                     // a control was used
        assertFalse(b.tick(16_000))
        assertTrue(b.tick(17_000))
    }

    @Test fun neverHidesUnderAFingerOrWhilePinned() {
        val b = BarState(); b.start(0)
        b.onDown(1_000)                        // dragging the bar
        assertFalse(b.tick(60_000))
        b.onUp(60_000)
        assertFalse(b.tick(64_000)); assertTrue(b.tick(65_000))
        val p = BarState(); p.start(0); p.pinned = true
        assertFalse(p.tick(100_000))
        assertEquals(Long.MAX_VALUE, p.msUntilHide(100_000))
    }

    @Test fun botTextDoesNotCountAsActivityButForceShowDoes() {
        val b = BarState(); b.start(0)
        assertEquals(2_000, b.msUntilHide(3_000))
        b.tick(5_000)
        b.forceShow(6_000)
        assertEquals(BarState.Mode.SHOWN, b.mode)
        assertFalse(b.tick(10_000)); assertTrue(b.tick(11_000))
    }
}
