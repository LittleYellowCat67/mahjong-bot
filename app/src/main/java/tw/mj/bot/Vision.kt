package tw.mj.bot

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 所有座標都是「縮放到寬 720」後的座標。 */
class Tile(
    val l: Int, val t: Int, val r: Int, val b: Int,
    val covered: Boolean, val leftN: Boolean, val rightN: Boolean,
    val feat: IntArray
) {
    val cx: Int get() = (l + r) / 2
    val cy: Int get() = (t + b) / 2
    val sideLocked: Boolean get() = leftN && rightN
    val free: Boolean get() = !covered && !sideLocked
    fun near(o: Tile) = abs(l - o.l) < 10 && abs(t - o.t) < 10
}

class TraySlot(val index: Int, val feat: IntArray)

class Analysis(val w: Int, val h: Int, val unit: Float, val tiles: List<Tile>, val tray: List<TraySlot>)

object Vision {
    const val W = 720
    const val MATCH = 15f       // 盤面牌對盤面牌
    const val MATCH_TRAY = 24f  // 托盤（尺寸不同，誤差較大）

    fun dist(a: IntArray, b: IntArray): Float {
        var s = 0L
        for (i in a.indices) s += abs(a[i] - b[i])
        return s.toFloat() / a.size
    }

    private fun isCream(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        return mn > 185 && mx - mn < 35
    }

    private fun tileLike(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        return (mn > 120 && mx - mn < 40) || (r > 85 && r - g > 45)
    }

    private class Run(val y: Int, val x0: Int, val x1: Int)

    /**
     * 偵測方式：每張牌面的「上緣」與「左緣」都有一條深色細框線，框線內側是很亮的牌面。
     * 下面一排的牌會蓋住上一排的側邊，所以不能用下緣判斷。
     */
    fun analyze(bmp: Bitmap): Analysis {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        val dark = BooleanArray(w * h)
        val bright = BooleanArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            dark[i] = mx < 115 && g <= r + 8 && r < 100
            bright[i] = mn > 222
        }

        val y0 = 270
        val y1 = min(h - 180, h - 8)
        val tm = BooleanArray(w * h)   // 上緣
        val lm = BooleanArray(w * h)   // 左緣
        for (y in y0 until y1) {
            for (x in 0 until w - 6) {
                val i = y * w + x
                if (!dark[i]) continue
                if (bright[i + 3 * w] && bright[i + 5 * w]) tm[i] = true
                if (bright[i + 3] && bright[i + 5]) lm[i] = true
            }
        }

        val runs = ArrayList<Run>()
        for (y in y0 until y1) {
            var x = 0
            while (x < w) {
                if (tm[y * w + x]) {
                    val s = x
                    while (x < w && tm[y * w + x]) x++
                    if (x - s >= 12) runs.add(Run(y, s, x))
                } else x++
            }
        }

        val longs = runs.map { it.x1 - it.x0 }.filter { it >= 60 }.sorted()
        val unit = if (longs.isEmpty()) 110f else longs[longs.size / 2].toFloat()
        val wf = (unit * 1.18f).toInt()
        val hf = (unit * 1.40f).toInt()

        val cands = ArrayList<Run>()
        for (rn in runs) {
            if (abs((rn.x1 - rn.x0) - unit) > 0.15f * unit) continue
            if (cands.any { abs(it.y - rn.y) < 6 && abs(it.x0 - rn.x0) < 10 }) continue
            cands.add(rn)
        }

        val tiles = ArrayList<Tile>()
        for (c in cands) {
            // 找左緣框線所在的那一欄
            val ya = c.y + (0.11f * unit).toInt()
            val yb = min(h - 1, c.y + (1.25f * unit).toInt())
            var best = 0f; var bx = -1
            for (x in max(0, c.x0 - (0.15f * unit).toInt()) until c.x0 - 2) {
                if (x + 1 >= w) break
                var n = 0
                for (y in ya until yb) if (lm[y * w + x] || lm[y * w + x + 1]) n++
                val f = n.toFloat() / max(1, yb - ya)
                if (f > best) { best = f; bx = x }
            }
            if (best < 0.6f || bx < 0) continue

            val left = bx; val top = c.y
            val right = left + wf; val bot = top + hf
            if (right >= w || bot >= h) continue

            // 是否被更上層的牌壓住：牌面內部出現別張牌的上緣或左緣
            val ix0 = left + 8; val ix1 = right - 4
            val iy0 = top + 8; val iy1 = bot - 8
            var cov = false
            for (o in runs) {
                if (o.y < iy0 || o.y > iy1) continue
                if (min(o.x1, ix1) - max(o.x0, ix0) >= 0.25f * unit) { cov = true; break }
            }
            if (!cov) {
                loop@ for (x in ix0 until ix1) {
                    var n = 0
                    for (y in iy0 until iy1) if (lm[y * w + x]) n++
                    if (n >= 0.5f * unit) { cov = true; break@loop }
                }
            }

            fun frac(xa0: Int, xb0: Int): Float {
                val xa = max(0, xa0); val xb = min(w, xb0)
                if (xb - xa < 3) return 0f
                var tot = 0; var hit = 0
                var y = top + (0.4f * unit).toInt()
                while (y < bot - (0.4f * unit).toInt()) {
                    var x = xa
                    while (x < xb) {
                        tot++; if (tileLike(px[y * w + x])) hit++
                        x += 3
                    }
                    y += 6
                }
                return if (tot == 0) 0f else hit.toFloat() / tot
            }
            val ln = frac(left - (0.3f * unit).toInt(), left - 3) > 0.6f
            val rnb = frac(right + (0.05f * unit).toInt(), right + (0.35f * unit).toInt()) > 0.6f

            val fw = right - left; val fh = bot - top
            val feat = feature(px, w,
                left + (0.12f * fw).toInt(), top + (0.12f * fh).toInt(),
                right - (0.12f * fw).toInt(), bot - (0.12f * fh).toInt())
            tiles.add(Tile(left, top, right, bot, cov, ln, rnb, feat))
        }

        return Analysis(w, h, unit, tiles, readTray(px, w, h))
    }

    /** 托盤：4 格，位於 x 190~530、y 152~262（寬 720 座標）。 */
    private fun readTray(px: IntArray, w: Int, h: Int): List<TraySlot> {
        val out = ArrayList<TraySlot>()
        for (k in 0 until 4) {
            val x0 = 190 + 85 * k; val x1 = x0 + 85
            val y0 = 152; val y1 = min(262, h)
            val sw = x1 - x0; val sh = y1 - y0
            val rowFrac = FloatArray(sh); val colFrac = FloatArray(sw)
            var total = 0
            for (y in 0 until sh) for (x in 0 until sw) {
                if (isCream(px[(y0 + y) * w + x0 + x])) {
                    total++; rowFrac[y] += 1f / sw; colFrac[x] += 1f / sh
                }
            }
            if (total < 0.3f * sw * sh) continue
            val ys = rowFrac.indices.filter { rowFrac[it] > 0.3f }
            val xs = colFrac.indices.filter { colFrac[it] > 0.3f }
            if (ys.size < 10 || xs.size < 10) continue
            val fy0 = ys.first(); val fy1 = ys.last(); val fx0 = xs.first(); val fx1 = xs.last()
            val fh = fy1 - fy0; val fw = fx1 - fx0
            val feat = feature(px, w,
                x0 + fx0 + (0.12f * fw).toInt(), y0 + fy0 + (0.12f * fh).toInt(),
                x0 + fx1 - (0.12f * fw).toInt(), y0 + fy1 - (0.12f * fh).toInt())
            out.add(TraySlot(k, feat))
        }
        return out
    }

    /** 把區域平均縮成 16x20 的 RGB 特徵。 */
    private fun feature(px: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): IntArray {
        val gw = 16; val gh = 20
        val f = IntArray(gw * gh * 3)
        val bw = max(1, x1 - x0); val bh = max(1, y1 - y0)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val sx0 = x0 + gx * bw / gw; val sx1 = max(sx0 + 1, x0 + (gx + 1) * bw / gw)
            val sy0 = y0 + gy * bh / gh; val sy1 = max(sy0 + 1, y0 + (gy + 1) * bh / gh)
            var r = 0; var g = 0; var b = 0; var n = 0
            for (y in sy0 until sy1) for (x in sx0 until sx1) {
                val c = px[y * w + x]
                r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255; n++
            }
            val o = (gy * gw + gx) * 3
            f[o] = r / n; f[o + 1] = g / n; f[o + 2] = b / n
        }
        return f
    }
}
