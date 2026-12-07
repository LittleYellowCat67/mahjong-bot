package com.mujie.jellybot

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import kotlin.math.abs

/**
 * v1.71: replay a whole log's frames through ONE Analyzer (as on the phone) and check the board never grows.
 * -Dreplay=dir of .raw frames (sorted = time order)
 * -Dmask=x0,y0,x1,y1 overlay rectangle in frame coordinates (optional)
 * -DexpectOy=… / -DexpectRows=… : the true board origin y / row count in frame coordinates (optional)
 */
class GridReplayTest {
    @Test fun replay() {
        val dirName = System.getProperty("replay")?.takeIf { it.isNotEmpty() } ?: return
        val an = Analyzer()
        System.getProperty("mask")?.takeIf { it.isNotEmpty() }?.let { m -> an.mask = listOf(m.split(",").map { it.trim().toInt() }.toIntArray()) }
        val expectOy = System.getProperty("expectOy")?.toFloatOrNull()
        val expectRows = System.getProperty("expectRows")?.toIntOrNull()
        var last = -1; var bad = 0
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val a = an.analyze(Img(w, h, px))
            val bd = a.board
            val cellsLine = a.log.lines().firstOrNull { it.startsWith("cells:") } ?: ""
            val other = a.log.lines().filter { it.startsWith("board:") || it.startsWith("grid phase") || it.startsWith("rope (sticky)") || it.startsWith("rope from") }.joinToString(" | ")
            println("${f.name} ${a.screen} D00=${a.deck.firstOrNull()} " + (bd?.let { "board ${it.cols}x${it.rows} o=(%.1f,%.1f) total=${it.total}".format(it.ox, it.oy) } ?: "board=null") + "  $cellsLine $other")
            if (bd == null) continue
            var why = ""
            if (last >= 0 && bd.total > last) why += " GREW $last->${bd.total}"
            if (expectOy != null && abs(bd.oy - expectOy) > bd.pitch * 0.5f && bd.at(0, 0) >= -1) {
                // origin may legitimately move DOWN once the top rows are cleared, never up
                if (bd.oy < expectOy - bd.pitch * 0.5f) why += " ORIGIN UP %.1f".format(bd.oy)
            }
            if (expectRows != null && bd.rows > expectRows) why += " ROWS ${bd.rows}"
            if (why.isNotEmpty()) { bad++; println("   !!$why") }
            last = bd.total
        }
        assertTrue("$bad bad frames", bad == 0)
    }
}

/** v1.72: rainbow drops. -Drainbow=dir of rb_<KEY|none>_*.raw; KEY = the one jelly that must be a rainbow drop. */
class RainbowTest {
    @Test fun rainbow() {
        val dirName = System.getProperty("rainbow")?.takeIf { it.isNotEmpty() } ?: return
        var bad = 0
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val a = Analyzer().analyze(Img(w, h, px))
            val all = a.holder.filterNotNull() + a.deck + a.deck2
            val rb = all.filter { it.rainbow }.map { it.key }
            val fw = all.filter { it.firework && !it.rainbow }.map { it.key }
            val want = f.name.split("_")[1].let { if (it == "none") emptyList() else listOf(it) }
            val ok = rb == want
            if (!ok) bad++
            println("${if (ok) "ok " else "BAD"} ${f.name} ${a.screen} rainbow=$rb firework=$fw deck=${a.deck} deck2=${a.deck2}")
        }
        assertTrue("$bad bad", bad == 0)
    }
}

/** v1.75: revive row. -Drevive=dir of .raw frames; each frame is read twice by one Analyzer with scanRevive on. */
class ReviveTest {
    @Test fun revive() {
        val dirName = System.getProperty("revive")?.takeIf { it.isNotEmpty() } ?: return
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val an = Analyzer(); an.scanRevive = true
            an.analyze(Img(w, h, px)); val a = an.analyze(Img(w, h, px))
            println("== ${f.name} ${a.screen}")
            println("   revive=${a.revive.map { "${it.key}:${it.color}:${it.ammo ?: "?"}${if (it.links.isNotEmpty()) "⛓" + it.links.joinToString(",") { l -> l.key } else ""}" }}")
            println("   holder=${a.holder.map { it?.let { j -> "${j.key}:${j.ammo ?: "?"}${if (j.links.isNotEmpty()) "⛓" + j.links.joinToString(",") { l -> l.key } else ""}" } }}")
            a.log.lines().filter { "holder ↔ revive" in it || it.startsWith("digits(") && ",1485" in it }.forEach { println("   $it") }
            if (a.screen == Screen.GAME && a.board != null) {
                val sb = StringBuilder(); val pl = Planner(); pl.trackBelt(a, 0, sb)
                val d = pl.decide(a, 0, sb)
                sb.lines().filter { it.startsWith("revive row") || it.startsWith("holderGroups") || it.trimStart().startsWith("cand ") }.forEach { println("   $it") }
                println("   DECISION $d")
            }
        }
    }
}

/** v1.77: SEAT WAIT replay (log 150650 L32 frames): prints candidates, SEAT WAIT lines and the decision. -Dseat=dir */
class SeatTest {
    @Test fun seat() {
        val dirName = System.getProperty("seat")?.takeIf { it.isNotEmpty() } ?: return
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val an = Analyzer()
            an.analyze(Img(w, h, px)); val a = an.analyze(Img(w, h, px))
            println("== ${f.name} ${a.screen} tap=${a.tap} lives=${a.lives} belt=${a.beltCount}/${a.beltCap} fromCounter=${a.beltFromCounter}")
            println("   holder=${a.holder.map { it?.let { j -> "${j.key}:${j.ammo ?: "?"}${if (j.links.isNotEmpty()) "⛓" + j.links.joinToString(",") { l -> l.key } else ""}" } }}")
            println("   deck=${a.deck.map { "${it.key}:${it.ammo ?: "?"}${if (it.links.isNotEmpty()) "⛓" + it.links.joinToString(",") { l -> l.key } else ""}" }} deck2=${a.deck2.map { "${it.key}:${it.ammo ?: "?"}${if (it.links.isNotEmpty()) "⛓" + it.links.joinToString(",") { l -> l.key } else ""}" }}")
            if (a.screen == Screen.GAME && a.board != null) {
                val sb = StringBuilder(); val pl = Planner(); pl.capTotal = 8; pl.trackBelt(a, 0, sb)
                val d = pl.decide(a, 0, sb)
                sb.lines().filter { it.startsWith("SEAT") || it.startsWith("ROOM") || it.startsWith("holderGroups") || it.startsWith("belt=") || it.trimStart().startsWith("cand ") || it.startsWith("search:") }.forEach { println("   $it") }
                println("   DECISION $d  seatWait=${pl.seatWaitSeats(0)}")
            }
        }
    }
}

/** v1.86: old vs new evaluation on the same frames (-Dab=dir of .raw). Prints both decisions per frame. */
class EvalAbTest {
    @Test fun ab() {
        val dirName = System.getProperty("ab")?.takeIf { it.isNotEmpty() } ?: return
        var deck = intArrayOf(0, 0); var hold = intArrayOf(0, 0); var waits = intArrayOf(0, 0); var diff = 0
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val an = Analyzer()
            an.analyze(Img(w, h, px)); val a = an.analyze(Img(w, h, px))
            if (a.screen != Screen.GAME || a.board == null) continue
            val logs = arrayOf(StringBuilder(), StringBuilder())
            val out = (0..1).map { v ->
                val sb = StringBuilder(); val pl = Planner(); pl.capTotal = 8
                pl.mobilityV2 = v == 1; pl.gradedDead = v == 1; pl.liquidation = v == 1
                pl.trackBelt(a, 0, sb)
                val d = pl.decide(a, 0, sb); logs[v].append(sb)
                val j = d?.jelly
                val s = if (d == null) "wait" else if (j == null) d.reason.take(40) else "${j.key}:${j.ammo ?: "?"}"
                when { d == null -> waits[v]++; j != null && j.inHolder -> hold[v]++; else -> deck[v]++ }
                s
            }
            if (out[0] != out[1]) diff++
            println("== ${f.name} belt=${a.beltCount}/${a.beltCap} holder=${a.holder.map { it?.let { j -> "${j.key}:${j.ammo ?: "?"}" } }} deck=${a.deck.map { "${it.key}:${it.ammo ?: "?"}" }}")
            println("   OLD ${out[0]}   NEW ${out[1]}${if (out[0] != out[1]) "   <-- differs" else ""}")
            if (out[0] != out[1]) for (v in 0..1) logs[v].lines().filter { it.trimStart().startsWith("first") || it.trimStart().startsWith("cand") || it.startsWith("search") }.take(12).forEach { println("   ${if (v == 0) "old" else "new"}| $it") }
        }
        println("SUMMARY old deck=${deck[0]} holder=${hold[0]} wait=${waits[0]} | new deck=${deck[1]} holder=${hold[1]} wait=${waits[1]} | differ=$diff")
    }
}

/** v1.87: SEAT WAIT while following the solver after a loss (log 153600 L43 try 2). -Dfollow=dir */
class FollowSeatTest {
    @Test fun follow() {
        val dirName = System.getProperty("follow")?.takeIf { it.isNotEmpty() } ?: return
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val an = Analyzer()
            an.analyze(Img(w, h, px)); val a = an.analyze(Img(w, h, px))
            if (a.screen != Screen.GAME || a.board == null) { println("== ${f.name} ${a.screen}"); continue }
            val sb = StringBuilder(); val pl = Planner(); pl.capTotal = 8; pl.lostBefore = true; pl.trackBelt(a, 0, sb)
            val d = pl.decide(a, 0, sb)
            println("== ${f.name} belt=${a.beltCount}/${a.beltCap} holder=${a.holder.map { it?.let { j -> "${j.key}:${j.ammo ?: "?"}" } }} deck=${a.deck.map { "${it.key}:${it.ammo ?: "?"}" }}")
            sb.lines().filter { it.startsWith("SEAT") || it.contains("solver: planned") || it.contains("following the plan") || it.trimStart().startsWith("cand ") && it.contains("seats") }.forEach { println("   $it") }
            println("   DECISION ${d?.jelly?.key ?: d?.reason ?: "wait"}  seatWait=${pl.seatWaitSeats(0)}")
        }
    }
}

/** v1.89: nets (L45). -Dnet=dir of .raw: prints the board with nets (digits = net index) and the deck. */
class NetTest {
    @Test fun nets() {
        val dirName = System.getProperty("net")?.takeIf { it.isNotEmpty() } ?: return
        for (f in File(dirName).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt()
            val b = ByteArray(w * h * 3); ins.readFully(b)
            val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
            val an = Analyzer(); an.netDebug = true; an.scanRevive = true
            an.analyze(Img(w, h, px)); an.analyze(Img(w, h, px)); val a = an.analyze(Img(w, h, px))
            println("== ${f.name} ${a.screen} tap=${a.tap} tap2=${a.tap2} revive=${a.revive}")
            a.log.lines().filter { it.startsWith("chain") || it.startsWith("rope") || it.startsWith("nets") || it.startsWith("net?") || it.startsWith("deck") || it.startsWith("  ") && it.contains(" n=") || it.startsWith("board") }.forEach { println("   $it") }
            a.board?.let { bd -> print(bd.ascii()) }
            if (a.screen == Screen.GAME && a.board != null) {
                val sb = StringBuilder(); val pl = Planner(); pl.capTotal = 8; pl.trackBelt(a, 0, sb)
                val d = pl.decide(a, 0, sb)
                sb.lines().filter { it.startsWith("deck groups") || it.startsWith("nets") || it.startsWith("belt") || it.startsWith("ammo") || it.trimStart().startsWith("first") || it.trimStart().startsWith("cand") || it.startsWith("search") }.forEach { println("   $it") }
                println("   DECISION ${d?.jelly?.key ?: d?.reason ?: "wait"}")
            }
        }
    }
}
