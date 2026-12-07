package com.mujie.jellybot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.DataInputStream
import kotlin.math.abs
import kotlin.math.hypot

class AdTest {
    private fun canvas(bg: Int) = Img(1080, 2400, IntArray(1080 * 2400) { bg })
    private fun disc(img: Img, cx: Int, cy: Int, r: Int, c: Int) {
        for (y in cy - r..cy + r) for (x in cx - r..cx + r) if (hypot((x - cx).toDouble(), (y - cy).toDouble()) <= r) img.px[y * img.w + x] = c
    }
    /** line of half-width hw */
    private fun line(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, hw: Double, c: Int) {
        val minX = minOf(x0, x1) - 10; val maxX = maxOf(x0, x1) + 10; val minY = minOf(y0, y1) - 10; val maxY = maxOf(y0, y1) + 10
        val dx = (x1 - x0).toDouble(); val dy = (y1 - y0).toDouble(); val len2 = dx * dx + dy * dy
        for (y in minY..maxY) for (x in minX..maxX) {
            val t = (((x - x0) * dx + (y - y0) * dy) / len2).coerceIn(0.0, 1.0)
            if (hypot(x - (x0 + t * dx), y - (y0 + t * dy)) <= hw) img.px[y * img.w + x] = c
        }
    }
    private fun xMark(img: Img, cx: Int, cy: Int, h: Int, hw: Double, c: Int) {
        line(img, cx - h, cy - h, cx + h, cy + h, hw, c); line(img, cx - h, cy + h, cx + h, cy - h, hw, c)
    }
    private fun noise(img: Img, seed: Int) {   // a busy "video" background
        val rnd = java.util.Random(seed.toLong())
        for (by in 0 until img.h step 40) for (bx in 0 until img.w step 40) {
            val c = (0xFF shl 24) or (rnd.nextInt(256) shl 16) or (rnd.nextInt(256) shl 8) or rnd.nextInt(256)
            for (y in by until minOf(by + 40, img.h)) for (x in bx until minOf(bx + 40, img.w)) img.px[y * img.w + x] = c
        }
    }

    @Test fun whiteXonDarkCircle() {
        for (seed in 1..5) {
            val img = canvas(0); noise(img, seed)
            disc(img, 1000, 130, 40, 0xFF303030.toInt()); xMark(img, 1000, 130, 15, 3.0, 0xFFFFFFFF.toInt())
            val sb = StringBuilder(); val h = AdX.find(img, log = sb); print(sb)
            assertNotNull(h); assertTrue(abs(h!!.x - 1000) < 8 && abs(h.y - 130) < 8)
        }
    }
    @Test fun greyXonWhite() {
        val img = canvas(0xFFFFFFFF.toInt())
        xMark(img, 70, 120, 18, 2.5, 0xFF8A8A8A.toInt())
        val h = AdX.find(img); assertNotNull(h); assertTrue(abs(h!!.x - 70) < 8 && abs(h.y - 120) < 8)
    }
    @Test fun bigXbottomRight() {
        val img = canvas(0xFF1050A0.toInt())
        xMark(img, 960, 2250, 30, 5.0, 0xFFFFFFFF.toInt())
        val h = AdX.find(img); assertNotNull(h); assertTrue(abs(h!!.x - 960) < 10 && abs(h.y - 2250) < 10)
    }
    @Test fun plusIsNotX() {
        val img = canvas(0xFF202020.toInt())
        disc(img, 120, 190, 30, 0xFF20A040.toInt())
        line(img, 100, 190, 140, 190, 4.0, 0xFFFFFFFF.toInt()); line(img, 120, 170, 120, 210, 4.0, 0xFFFFFFFF.toInt())
        assertNull(AdX.find(img))
    }
    @Test fun stripesAreNotX() {
        val img = canvas(0xFF000000.toInt())
        for (k in -20..20) line(img, 800 + k * 30, 40, 800 + k * 30 + 400, 440, 3.0, 0xFFFFFFFF.toInt())
        assertNull(AdX.find(img))
    }
    @Test fun middleIsIgnored() {
        val img = canvas(0xFF000000.toInt()); xMark(img, 540, 1200, 20, 3.0, 0xFFFFFFFF.toInt())
        assertNull(AdX.find(img))
    }
    @Test fun noiseOnly() { for (seed in 10..30) { val img = canvas(0); noise(img, seed); assertNull("seed $seed", AdX.find(img)) } }

    /** real screenshots: game screens must give no X; out of space must offer the yellow ad button */
    @Test fun realShots() {
        val d = System.getProperty("adshots"); if (d.isNullOrEmpty()) return
        for (f in File(d).listFiles()!!.sorted()) {
            if (!f.name.endsWith(".raw")) continue
            val ins = DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val hh = ins.readInt()
            val b = ByteArray(w * hh * 3); ins.readFully(b)
            val img = Img(w, hh, IntArray(w * hh) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
            val sb = StringBuilder(); val t0 = System.nanoTime(); val h = AdX.find(img, log = sb)
            val an = Analyzer().analyze(img)
            println("${f.name}: adX=$h (${(System.nanoTime() - t0) / 1_000_000} ms)  screen=${an.screen} tap=${an.tap} tap2=${an.tap2}\n${an.log}")
            if (f.name.startsWith("oos")) { assertEquals(Screen.OUT_OF_SPACE, an.screen); assertNotNull(an.tap); assertNull(h) }
            if (f.name.startsWith("ad_")) assertNotNull(h)
            if (f.name.startsWith("game")) assertNull(h)
        }
    }
}

/** v1.63 cloth-covered jellies (L25, log 105553; frames are saved at 1/3 scale) */
class ClothTest {
    @Test fun frames() {
        val d = System.getProperty("cloth"); if (d.isNullOrEmpty()) return
        val expect = mapOf("cloth3" to listOf(false, false, false, true, true, true), "cloth1_white1" to listOf(false, false, false, true),
            "nocloth" to listOf(false, false, false), "black" to listOf(false, false), "holder______" to listOf(false, false, false, true, true, true))
        for (f in java.io.File(d).listFiles()!!.filter { it.name.endsWith(".raw") }.sorted()) {
            val ins = java.io.DataInputStream(f.inputStream().buffered())
            val w = ins.readInt(); val h = ins.readInt(); val b = ByteArray(w * h * 3); ins.readFully(b)
            val img = Img(w, h, IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) })
            val a = Analyzer().analyze(img)
            val js = a.deck.sortedBy { it.x } + a.deck2.sortedBy { it.x }
            println("${f.name}: ${a.screen} " + js.joinToString(" ") { "$it" })
            expect[f.name.removeSuffix(".raw")]?.let { org.junit.Assert.assertEquals(f.name, it, js.map { j -> j.cloth }) }
            // v1.65 fireworks: only fw_l27 has one (deck2, right column); every other frame none
            val fw = js.map { it.firework }
            if (f.name.startsWith("fw_l27")) org.junit.Assert.assertEquals(f.name, listOf(false, false, false, false, false, true), fw)
            else org.junit.Assert.assertTrue(f.name + " has no firework", fw.none { it })
            // v1.64 holder: name holder_<5 chars> c/m/p = occupied, _ = empty
            if (f.name.startsWith("holder_")) {
                val want = f.name.removePrefix("holder_").take(5).map { it != '_' }
                val q = Analyzer().also { it.analyze(img) }.quickHolder(img).map { it != null }
                println("  holder=${a.holder.toList()} quick=$q")
                org.junit.Assert.assertEquals(f.name + " full", want, a.holder.map { it != null })
                org.junit.Assert.assertEquals(f.name + " quick", want, q)
            }
        }
    }
}
