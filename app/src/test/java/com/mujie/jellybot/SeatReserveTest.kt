package com.mujie.jellybot

import org.junit.Assert.*
import org.junit.Test

class SeatReserveTest {
    @Test fun noReservationKeepsOldPressure() {
        assertTrue(SeatReserve.spamPressure(3, 2, 0))
        assertTrue(SeatReserve.spamPressure(4, 1, 0))
        assertFalse(SeatReserve.spamPressure(3, 1, 0))
    }

    /** log 114711 10:53 / 10:59: holder 3 + 2 back, holder 4 + 1 back during SEAT WAIT -> must NOT re-send */
    @Test fun reservationOnlyOnOverflow() {
        assertFalse(SeatReserve.spamPressure(3, 2, 2))
        assertFalse(SeatReserve.spamPressure(4, 1, 3))
        assertFalse(SeatReserve.spamPressure(5, 0, 2))
        assertTrue(SeatReserve.spamPressure(5, 1, 2))
        assertTrue(SeatReserve.spamPressure(4, 2, 3))
    }

    @Test fun reservationPrefersFewestSeats() {
        val seats = mapOf(0 to 3, 1 to 1, 2 to 2); val since = mapOf(0 to 300L, 1 to 100L, 2 to 200L)
        assertEquals(listOf(1, 2, 0), SeatReserve.order(listOf(0, 1, 2), { seats[it]!! }, { since[it]!! }, 2))
        assertEquals(listOf(0, 2, 1), SeatReserve.order(listOf(0, 1, 2), { seats[it]!! }, { since[it]!! }, 0))
    }
}
