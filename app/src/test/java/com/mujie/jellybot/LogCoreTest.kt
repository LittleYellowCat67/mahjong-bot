package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.32: log levels, format, context ids, de-duplication (acceptance item 1 of the 12/07 request) */
class LogCoreTest {
    @Test fun levelsOfTypicalLines() {
        assertEquals(LogLevel.INFO, LogClassifier.classify("TAP D01(297,1233)#fffca9 a=40 cl=5 : plan d8", true))
        assertEquals(LogLevel.DEBUG, LogClassifier.classify("digits(547,1233): '6' rejected d=60.5", false))
        assertEquals(LogLevel.DEBUG, LogClassifier.classify("  A: #272f33 n=230", false))
        assertEquals(LogLevel.DEBUG, LogClassifier.classify("......ABCCCA..............ACCCBA......", false))
        assertEquals(LogLevel.DEBUG, LogClassifier.classify("levelmem: L18 try11 ptr=[12, 9, 8, 22] known=[15, 14, 12, 25] moves=64 rules=10", false))
        assertEquals(LogLevel.WARN, LogClassifier.classify("COLOUR CHECK: more ammo than cubes for 1 (#fb8404 orange): 130/81", false))
        assertEquals(LogLevel.WARN, LogClassifier.classify("TAP NO EFFECT slot 2 (#1) – counter 1/5", true))
        assertEquals(LogLevel.WARN, LogClassifier.classify("!! model mismatch: L(5 a=40) predicted 9 hits but hit nothing", false))
        assertEquals(LogLevel.WARN, LogClassifier.classify("=== OUT OF SPACE -> close (X) and restart #3", true))
        assertEquals(LogLevel.ERROR, LogClassifier.classify("step error #1: java.lang.IllegalStateException: x", true))
        assertEquals(LogLevel.ERROR, LogClassifier.classify("incident save failed: java.io.IOException", true))
        assertEquals(LogLevel.INFO, LogClassifier.classify("=== START", true))
        assertEquals(LogLevel.INFO, LogClassifier.classify("OUTCOME L(5 a=40) predicted 9 actual 9 ok", false))
        assertEquals(LogLevel.WARN, LogClassifier.classify("OUTCOME L(5 a=40) predicted 9 actual 2 MISS", false))
        assertEquals(LogLevel.DEBUG, LogClassifier.classify("some detail", false))
        assertEquals(LogLevel.INFO, LogClassifier.classify("some message", true))
        assertEquals(LogLevel.WARN, LogLevel.parse("w")); assertEquals(LogLevel.DEBUG, LogLevel.parse("debug"))
    }

    @Test fun formatAndParse() {
        val c = LogCtx(); assertEquals("[-]", c.tag())
        c.enterLevel("L18", 3); c.nextDecision(); c.nextDecision()
        assertEquals("[L18#3 d2]", c.tag())
        val a = LogFormat.first("14:56:15.675", LogLevel.INFO, c.tag(), "levelmem: L18 try11 ptr=[1, 2]")
        assertEquals("14:56:15.675 I [L18#3 d2] levelmem: L18 try11 ptr=[1, 2]", a)
        val b = LogFormat.cont("14:56:15.675", LogLevel.DEBUG, "belt speed=0.7")
        for ((line, body) in listOf(a to "levelmem: L18 try11 ptr=[1, 2]", b to "belt speed=0.7", "14:56:15.675 old style line" to "old style line")) {
            val m = LogFormat.PARSE.find(line)!!
            assertEquals(body, m.groupValues[6])
        }
        c.leaveLevel(); assertEquals("[-]", c.tag())
    }

    @Test fun eventsAsKeyValueAndJson() {
        val f = listOf("lvl" to "L18", "result" to "OUT OF SPACE", "ms" to 1234L, "cubes" to listOf(1, 2), "x" to null, "r" to 0.5)
        assertEquals("lvl=L18 result=\"OUT OF SPACE\" ms=1234 cubes=[1,2] x=- r=0.50", LogFormat.kv(f))
        val c = LogCtx(); c.enterLevel("L18", 2)
        val j = LogFormat.json(5L, "LEVEL_END", c, f)
        assertTrue(j, j.startsWith("{\"t\":5,\"ev\":\"LEVEL_END\",\"lvl\":\"L18\",\"att\":2,\"dec\":0,\"f\":0,"))
        assertTrue(j, j.contains("\"result\":\"OUT OF SPACE\"") && j.contains("\"cubes\":[1,2]") && j.contains("\"x\":null"))
        val o = org.json.JSONObject(j)           // valid JSON
        assertEquals(1234, o.getInt("ms"))
        assertEquals("a\\\"b\\n", LogFormat.q("a\"b\n").removeSurrounding("\""))
    }

    @Test fun repeatsAreCountedNotWritten() {
        val d = LogDeduper(15_000)
        val due = ArrayList<String>()
        assertTrue(d.offer("popup -> close X (676, 259)", 0, due))
        for (t in 1..9) assertFalse(d.offer("popup -> close X (676, 259)", t * 1500L, due))
        assertTrue(due.isEmpty())
        assertTrue(d.offer("something else", 14_000, due))
        assertTrue(due.isEmpty())
        // after the window: the summary is due, and the message is written again
        assertTrue(d.offer("popup -> close X (676, 259)", 16_000, due))
        assertEquals(1, due.size)
        assertTrue(due[0], due[0].contains("repeated 9x"))
        assertEquals(9L, d.suppressedTotal)
    }

    @Test fun boardAsciiOnlyWhenChanged() {
        val bd = BoardDedup()
        val board = listOf("......ABCCCA......", "......ACDEBC......", "......AFDDEB......", "......ABDDDE......")
        val a = bd.compact(listOf("wait belt=4") + board + listOf("belt speed=0.7"), "10:00:00.000")
        assertEquals(6, a.size)
        val b = bd.compact(listOf("wait belt=4") + board + listOf("belt speed=0.7"), "10:00:01.000")
        assertEquals(3, b.size)
        assertTrue(b[1].contains("unchanged since 10:00:00.000"))
        val c = bd.compact(listOf("TAP") + board.map { it.replace('A', '.') }, "10:00:02.000")
        assertEquals(5, c.size)
    }

    @Test fun perfStats() {
        val p = PerfStats(64)
        for (i in 1..100) p.add("plan", i.toLong())
        val s = p.snapshot()["plan"]!!
        assertEquals(100L, s.count); assertEquals(50.5, s.avg, 1e-9); assertEquals(100L, s.max)
        assertTrue("p95=${s.p95}", s.p95 >= 95)          // over the last 64 values
        assertTrue(p.snapshot().isEmpty())
    }
}
