package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File

/** v2.01 (user 12/02): out of lives during a restart -> "Jelly Journey" offer (close top-right X) -> Out of lives (Watch +1) */
class LivesPopupTest {
    private fun load(name: String): Img? {
        val f = File(System.getProperty("shots2")?.takeIf { it.isNotEmpty() } ?: return null, "$name.raw")
        if (!f.exists()) return null
        val ins = DataInputStream(f.inputStream().buffered())
        val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        return Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
    }

    @Test
    fun journeyOfferClosesWithTopRightX() {
        val img = load("journey") ?: return
        val a = Analyzer().analyze(img)
        println("journey: ${a.screen} tap2=${a.tap2} lives=${a.lives}")
        assertEquals(Screen.POPUP, a.screen)
        val x = a.tap2!!
        assertTrue("X at the top right: $x", x.first in 940..1055 && x.second in 125..250)
        assertNull(a.lifeAd)
    }

    @Test
    fun outOfLivesWatchButton() {
        val img = load("lives") ?: return
        val a = Analyzer().analyze(img)
        println("lives: ${a.screen} tap2=${a.tap2} lives=${a.lives} lifeAd=${a.lifeAd}")
        assertEquals(Screen.POPUP, a.screen); assertEquals(0, a.lives)
        val t = a.lifeAd; assertNotNull(t)
        assertTrue("left part of the yellow button: $t", t!!.first in 150..260 && t.second in 1200..1380)
    }

    @Test
    fun refillOnlyIsNeverTapped() {
        val img = load("lives_norefill") ?: return
        val a = Analyzer().analyze(img)
        println("refill only: ${a.screen} lives=${a.lives} lifeAd=${a.lifeAd}")
        assertEquals(0, a.lives); assertNull(a.lifeAd)
    }
}

/** v2.04 (log 080957, L57): a 46-cube-wide board (pitch 14.7 px) was read at double pitch -> white cubes looked grey */
class SmallPitchTest {
    @Test
    fun l57SmallPitch() {
        val f = File(System.getProperty("shots2")?.takeIf { it.isNotEmpty() } ?: return, "l57.raw"); if (!f.exists()) return
        val ins = DataInputStream(f.inputStream().buffered()); val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        val img = Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
        val an = Analyzer()
        var a = an.analyze(img); repeat(3) { a = an.analyze(img) }
        val board = a.board!!
        println(a.log.lines().filter { it.startsWith("pitch") || it.startsWith("board") || it.startsWith("  ") }.take(20).joinToString("\n"))
        println("deck: ${a.deck}\ndeck2: ${a.deck2}")
        assertTrue("pitch ~14.7: ${board.pitch}", board.pitch in 13.5f..16f)
        assertTrue("white jellies must match a board colour: ${a.deck}", a.deck.count { it.color.r > 240 && it.cluster >= 0 } >= 4)
    }
}

/** v2.05 (log 083857, L59): game frames with a full revive row were read as popups and a red jelly tapped as "close X" */
class RevivePopupTest {
    private fun load(n: String): Img? {
        val f = File(System.getProperty("shots2")?.takeIf { it.isNotEmpty() } ?: return null, "$n.raw"); if (!f.exists()) return null
        val ins = DataInputStream(f.inputStream().buffered()); val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        return Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
    }
    @Test
    fun gameFramesWithReviveRowAreGame() {
        for (n in listOf("g59a", "g59b", "g59c")) {
            val img = load(n) ?: return
            val a = Analyzer().analyze(img)
            println("$n: ${a.screen} tap2=${a.tap2} quick=${Analyzer().quickIsGame(img)}")
            assertTrue("$n must not be a popup", a.screen != Screen.POPUP)
        }
        for (n in listOf("journey", "lives")) {
            val img = load(n) ?: return
            val a = Analyzer().analyze(img)
            println("$n: ${a.screen}")
            assertEquals(Screen.POPUP, a.screen)
        }
    }
}

/** v2.11 (log 095547): after a Watch tap the button shows a spinner; it is not tapped again while loading */
class LifeAdLoadingTest {
    private fun load(n: String): Img? {
        val f = File(System.getProperty("shots2")?.takeIf { it.isNotEmpty() } ?: return null, "$n.raw"); if (!f.exists()) return null
        val ins = DataInputStream(f.inputStream().buffered()); val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        return Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
    }
    @Test
    fun spinnerIsLoading() {
        val l = load("lives_loading") ?: return; val n = load("lives_again") ?: return
        val a = Analyzer().analyze(l); val b = Analyzer().analyze(n)
        println("loading: lives=${a.lives} lifeAd=${a.lifeAd} loading=${a.lifeAdLoading}\nagain: lives=${b.lives} lifeAd=${b.lifeAd} loading=${b.lifeAdLoading}")
        assertEquals(0, a.lives); assertTrue(a.lifeAdLoading); assertNull(a.lifeAd)
        assertEquals(0, b.lives); assertNotNull(b.lifeAd)
    }
}

/** v2.11: a re-read request for a cube that is there finds it (screen centre -> board memory key mapping) */
class RecheckMappingTest {
    @Test
    fun recheckFindsTheCube() {
        val f = File(System.getProperty("shots2")?.takeIf { it.isNotEmpty() } ?: return, "l57.raw"); if (!f.exists()) return
        val ins = DataInputStream(f.inputStream().buffered()); val w = ins.readInt(); val h = ins.readInt()
        val b = ByteArray(w * h * 3); ins.readFully(b)
        val img = Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
        val an = Analyzer(); var a = an.analyze(img); repeat(4) { a = an.analyze(img) }
        val bd = a.board!!
        val idx = bd.cells.indices.filter { bd.cells[it] >= 0 }.let { listOf(it.first(), it[it.size / 2], it.last()) }
        an.recheckCells(idx.map { i -> (bd.ox + (i % bd.cols + 0.5f) * bd.pitch) to (bd.oy + (i / bd.cols + 0.5f) * bd.pitch) })
        val a2 = an.analyze(img)
        val lines = a2.log.lines().filter { it.contains("re-read") || it.contains("missed cube") }
        println(lines.joinToString("\n"))
        assertTrue("all 3 found and confirmed: $lines", lines.any { it.contains("colour confirmed") } && lines.none { it.contains("already cleared") || it.contains("pending") })
    }
}
