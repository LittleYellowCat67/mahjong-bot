package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** v1.81: the +1 booster makes the counter n/6; a new total is adopted only after 3 matching reads. */
class SeatCapTest {
    @Test
    fun boosterAndMisreads() {
        val an = Analyzer()
        assertEquals(2 to 5, an.acceptCounter(2 to 5))
        assertNull(an.acceptCounter(0 to 7))            // one stray read (log 164358: "0/7")
        assertEquals(5, an.seatCap)
        assertNull(an.acceptCounter(3 to 8))            // never plausible
        assertNull(an.acceptCounter(3 to 6)); assertNull(an.acceptCounter(3 to 6))
        assertEquals(3 to 6, an.acceptCounter(3 to 6))  // third read in a row: booster on
        assertEquals(6, an.seatCap)
        assertNull(an.acceptCounter(1 to 5))            // a single /5 read now is the odd one
        assertEquals(1 to 6, an.acceptCounter(1 to 6))
    }
}
