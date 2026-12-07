package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * v2.32 chain anchoring (LevelMemory.absorbClaw): between two settled Claw reads of one attempt a column moved by the
 * unique shift that lines the reads up, so a drifted pointer is put back before the rows are written.
 */
class LevelMemoryChainTest {
    private val A = Rgb(200, 0, 0); private val B = Rgb(0, 200, 0); private val C = Rgb(0, 0, 200)
    private val D = Rgb(200, 200, 0); private val E = Rgb(0, 200, 200); private val F = Rgb(200, 0, 200)
    private val G = Rgb(100, 100, 100); private val H = Rgb(250, 250, 250); private val I = Rgb(30, 30, 30)
    private val J = Rgb(250, 120, 0)

    private fun mem(): LevelMemory {
        val kv = HashMap<String, String>()
        return LevelMemory(object : KvStore { override fun get(k: String) = kv[k]; override fun put(k: String, v: String) { kv[k] = v } })
    }
    private fun start(m: LevelMemory, f0: Rgb, f1: Rgb) {
        val deck = listOf(Jelly(false, 0, 171, 1233, f0, 40, -1), Jelly(false, 1, 297, 1233, f1, 40, -1))
        m.begin("LX", Analysis(Screen.GAME, null, arrayOfNulls(5), deck, emptyList(), emptyList(), null, ""), StringBuilder())
    }

    @Test fun shiftIsUniqueOrNothing() {
        val m = mem()
        val prev = listOf(A to 20, B to 20, C to 10, D to 20, E to 20)
        assertEquals(2, m.chainShift(prev, listOf(C to 10, D to 20, E to 20, F to 20, G to 20)))
        assertEquals(0, m.chainShift(prev, listOf(A to null, B to 20, C to 10, D to null, E to 20)))   // unread numbers still line up
        assertNull("no shift lines up", m.chainShift(prev, listOf(F to 20, G to 20, H to 20)))
        val same = listOf(A to 20, A to 20, A to 20, A to 20, A to 20)
        assertNull("a run of identical rows lines up at several shifts", m.chainShift(same, same))
        assertNull("the same colour with another number is another jelly", m.chainShift(prev, listOf(C to 20, D to 20, E to 20)))
    }

    @Test fun driftedPointerIsPutBack() {
        val m = mem(); m.anchorOnClaw = false
        start(m, A, B)
        val sb = StringBuilder()
        // level-start peek: the chains start at the real front (pointer 0, first row = the front seen at the start)
        m.absorbClaw(listOf(173 to listOf(A to 40, B to 20, C to 20, D to 10, E to 20), 298 to listOf(B to 40, F to 20, G to 20, H to 20, I to 20)), sb)
        // one jelly of column 0 left, but the pointer counted 3 launches
        m.replayPointers(intArrayOf(3, 0))
        m.absorbClaw(listOf(173 to listOf(B to 20, C to 20, D to 10, E to 20, J to 20), 298 to listOf(B to 40, F to 20, G to 20, H to 20, I to 20)), sb)
        assertEquals(listOf(1, 0), m.ptrNow)
        assertEquals(-2, m.lastAnchor[0]); assertEquals(0, m.lastAnchor[1])
        assertEquals(J, m.entry(0, 5)!!.first)                 // the new row went to its true depth (1 + 4), not 3 + 4
        assertEquals(Triple(B, 20, true), m.entry(0, 1))
        assertEquals(6, m.columns()[0].size)
    }

    @Test fun noChainWithoutTheRealFront() {
        val m = mem(); m.anchorOnClaw = false
        start(m, A, B)
        val sb = StringBuilder()
        // the first read already misses the start front (a launch the pointer never saw): no chain, pointer used as it is
        m.absorbClaw(listOf(173 to listOf(B to 20, C to 20, D to 10, E to 20, J to 20)), sb)
        m.replayPointers(intArrayOf(3, 0))
        m.absorbClaw(listOf(173 to listOf(C to 20, D to 10, E to 20, J to 20, F to 20)), sb)
        assertEquals(0, m.lastAnchor[0]); assertEquals(listOf(3, 0), m.ptrNow)
    }

    @Test fun unsettledReadsNeitherStartNorMoveTheChain() {
        val m = mem(); m.anchorOnClaw = false
        start(m, A, B)
        val sb = StringBuilder()
        m.absorbClaw(listOf(173 to listOf(A to null, B to null, C to null, D to null, E to null)), sb, clean = false)
        m.replayPointers(intArrayOf(2, 0))
        m.absorbClaw(listOf(173 to listOf(B to null, C to null, D to null, E to null, J to null)), sb, clean = false)
        assertEquals(listOf(2, 0), m.ptrNow)                    // unsettled: nothing anchored
        // a new attempt: the chain starts again at the front
        start(m, A, B)
        m.absorbClaw(listOf(173 to listOf(A to 40, B to 20, C to 20, D to 10, E to 20)), sb)
        m.replayPointers(intArrayOf(0, 0))
        m.absorbClaw(listOf(173 to listOf(C to 20, D to 10, E to 20, J to 20, F to 20)), sb)
        assertEquals(listOf(2, 0), m.ptrNow)                    // the pointer missed both launches; the chain saw them
    }
}
