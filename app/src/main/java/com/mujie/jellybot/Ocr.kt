package com.mujie.jellybot

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * Reads the ammo number on each jelly, the "n/5" belt counter and the level number
 * (bundled ML Kit model, offline). Each jelly is cropped separately and the crops are
 * laid side by side with wide gaps in ONE image, so a rope between two jellies can no
 * longer merge "10" and "20" into "1020". Results are cached by slot+colour+digit shape.
 */
object Ocr {
    private val rec by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val cache = HashMap<String, Int>()
    var calls = 0; private set

    fun reset() = cache.clear()

    private fun clean(t: String): String = buildString {
        for (ch in t) append(
            when (ch) {
                'O', 'o', 'D', 'Q', 'U' -> '0'
                'I', 'l', '|', 'i', '!', 'L', 'j', 'J' -> '1'
                'Z', 'z' -> '2'
                'S', 's' -> '5'
                'B' -> '8'
                'G', 'b' -> '6'
                'g', 'q' -> '9'
                'T' -> '7'
                'A' -> '4'
                else -> if (ch.isDigit()) ch else ' '
            }
        )
    }.replace(" ", "")

    private fun sig(j: Jelly) = "${if (j.inHolder) "H" else "D${j.row}"}${j.x / 40}:${j.color.r / 24},${j.color.g / 24},${j.color.b / 24}:${j.numSig}"

    private fun run(bmp: Bitmap): List<Triple<Int, Int, String>> {
        calls++
        val res = Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0)), 3, TimeUnit.SECONDS)
        val out = ArrayList<Triple<Int, Int, String>>()
        for (b in res.textBlocks) for (l in b.lines) for (e in l.elements) {
            val box = e.boundingBox ?: continue
            out += Triple(box.centerX(), box.centerY(), e.text)
        }
        return out
    }

    private fun crop(img: Img, x0: Int, y0: Int, w: Int, h: Int, dst: IntArray, dstW: Int, dx: Int) {
        for (y in 0 until h) for (x in 0 until w) dst[y * dstW + dx + x] = img.c(x0 + x, y0 + y)
    }

    /** Fills [Jelly.ammo]; only OCRs jellies that are new or changed since last time. */
    fun read(img: Img, jellies: List<Jelly>, log: StringBuilder) {
        val todo = ArrayList<Jelly>()
        for (j in jellies) { val c = cache[sig(j)]; if (c != null) j.ammo = c else todo += j }
        if (todo.isEmpty()) return
        val s = img.w / 1080f
        val cw = (150 * s).toInt(); val ch = (100 * s).toInt(); val gap = (90 * s).toInt()
        val W = todo.size * (cw + gap) + gap
        val px = IntArray(W * ch) { 0xFF808080.toInt() }
        todo.forEachIndexed { i, j -> crop(img, j.x - cw / 2, j.y - ch / 2, cw, ch, px, W, gap + i * (cw + gap)) }
        val bmp = Bitmap.createBitmap(px, W, ch, Bitmap.Config.ARGB_8888)
        try {
            val found = run(bmp)
            log.append("ocr(${todo.size}): ${found.joinToString { it.third + "@" + it.first }}\n")
            todo.forEachIndexed { i, j ->
                val x0 = gap + i * (cw + gap)
                val txt = found.filter { it.first in (x0 - gap / 3)..(x0 + cw + gap / 3) }.sortedBy { it.first }.joinToString("") { it.third }
                val digits = clean(txt)
                val v = if (digits.isNotEmpty() && digits.length <= 3) digits.toInt().takeIf { it in 0..300 } else null
                j.ammo = v
                if (v != null) cache[sig(j)] = v
            }
        } catch (e: Throwable) { log.append("ocr failed: $e\n") } finally { bmp.recycle() }
        val live = jellies.map { sig(it) }.toSet()
        cache.keys.retainAll(live)
    }

    private fun box(img: Img, b: IntArray): Bitmap {
        val w = b[2] - b[0]; val h = b[3] - b[1]
        val px = IntArray(w * h)
        crop(img, b[0], b[1], w, h, px, w, 0)
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** (free, capacity) from the "n/5" belt counter, or null if unreadable. */
    fun readCounter(img: Img, b: IntArray, log: StringBuilder): Pair<Int, Int>? {
        val bmp = box(img, b)
        return try {
            val txt = run(bmp).joinToString("") { it.third }.replace(" ", "")
                .replace('O', '0').replace('o', '0').replace('D', '0').replace('Q', '0')
                .replace('S', '5').replace('s', '5').replace('l', '1').replace('I', '1')
            val m = Regex("(\\d)[/|\\\\7](\\d)").find(txt) ?: Regex("^(\\d)1(\\d)$").find(txt) ?: Regex("^(\\d)(5)$").find(txt)
            log.append("counter='$txt'\n")
            val free = m?.groupValues?.get(1)?.toInt() ?: return null
            val cap = m.groupValues[2].toInt()
            if (cap in 3..9 && free in 0..cap) free to cap else null
        } catch (e: Throwable) { log.append("counter ocr failed: $e\n"); null } finally { bmp.recycle() }
    }

    /** "Level 8" pill at the top. */
    fun readLevel(img: Img): Int? {
        val s = img.w / 1080f
        val bmp = box(img, intArrayOf((390 * s).toInt(), (112 * s).toInt(), (690 * s).toInt(), (210 * s).toInt()))
        return try {
            val txt = run(bmp).joinToString(" ") { it.third }
            // "Level 10" may come back as "Leve1 1O" or "Level 1 0": take every digit after the word
            val t = txt.replace("Leve1", "Level").replace("LeveI", "Level")
            val after = t.substringAfter("evel", t).replace('O', '0').replace('o', '0').replace('l', '1').replace('I', '1')
            after.filter { it.isDigit() }.take(4).toIntOrNull()
        } catch (e: Throwable) { null } finally { bmp.recycle() }
    }
}
