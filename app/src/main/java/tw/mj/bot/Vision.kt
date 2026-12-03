package tw.mj.bot

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** 所有座標都是「縮放到寬 720」後的座標。 */
class Tile(
    val l: Int, val t: Int, val r: Int, val b: Int,
    val covered: Boolean, val leftN: Boolean, val rightN: Boolean,
    val feat: Feat?
) {
    /** 整個牌面縮成 32x40 的 RGB，用來和「圖庫」做部分比對 */
    var face: IntArray = IntArray(0)
    /** 壓在這張牌上面、而且偵測得到的牌（索引） */
    val coverers = ArrayList<Int>()
    /** 牌面 32x40 格中，沒被壓住、看得到的格子 */
    var vis: BooleanArray = BooleanArray(0)

    val cx: Int get() = (l + r) / 2
    val cy: Int get() = (t + b) / 2
    val sideLocked: Boolean get() = leftN && rightN
    val free: Boolean get() = !covered && !sideLocked
    fun near(o: Tile) = abs(l - o.l) < 10 && abs(t - o.t) < 10
}

class TraySlot(val index: Int, val feat: Feat)

/** 牌面圖案特徵：只取圖案本身的外框（不受牌面裁切位置、大小影響），縮成 16x16，加上長寬比。 */
class Feat(val v: IntArray, val asp: Float)

class Analysis(val w: Int, val h: Int, val unit: Float, val tiles: List<Tile>, val tray: List<TraySlot>)

object Vision {
    const val W = 720
    /*
     * 牌種合併必須偏保守：把不同牌誤併在一起，會讓規劃器以為能配對，直接
     * 把托盤塞滿；反過來，把牌暫時當成未知只會少走一步。因此此門檻只接受
     * 「圖案指紋很接近」的結果，並由 Planner 再檢查第一、二名的差距。
     */
    const val MATCH = 18f
    const val MATCH_MARGIN = 4.5f

    /** 縮圖 cell 是否仍是牌面的淺色背景，而不是牌面圖案。 */
    private fun paper(r: Int, g: Int, b: Int): Boolean {
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        // 牌面有米白、灰白和 JPEG 陰影；它們都不該變成圖案的一部分。
        return mn > 150 && mx - mn < 100
    }

    /** 粗略色類別讓黑、紅、綠等明顯不同的圖案不會只因輪廓相近而合併。 */
    private fun inkKind(r: Int, g: Int, b: Int): Int = when {
        paper(r, g, b) -> 0
        max(r, max(g, b)) < 145 && max(r, max(g, b)) - min(r, min(g, b)) < 85 -> 1 // 黑／深灰
        r > g + 30 && r > b + 30 -> 2                                                   // 紅
        g > r + 18 && g > b + 12 -> 3                                                   // 綠
        b > r + 22 && b > g + 12 -> 4                                                   // 藍
        else -> 5
    }

    fun dist(a: Feat?, b: Feat?): Float {
        if (a == null || b == null) return Float.MAX_VALUE
        if (a.v.size != 16 * 16 * 3 || b.v.size != 16 * 16 * 3) return Float.MAX_VALUE
        // 圖案外框裁切不是每幀都落在同一個 16×16 cell。比較前在 ±1 cell 對齊，
        // 並捨棄最外圈。舊版把大面積的白底也拿來平均，三筒、五筒等不同圖案
        // 會被白底稀釋成同一種類；這裡只比較圖案前景，缺筆或多筆要付明確代價。
        var best = Float.MAX_VALUE
        for (dy in -1..1) for (dx in -1..1) {
            var s = 0f; var union = 0; var overlap = 0; var inkA = 0; var inkB = 0
            for (y in 1 until 15) for (x in 1 until 15) {
                val bx = x + dx; val by = y + dy
                if (bx !in 1 until 15 || by !in 1 until 15) continue
                val oa = (y * 16 + x) * 3; val ob = (by * 16 + bx) * 3
                val ar = a.v[oa]; val ag = a.v[oa + 1]; val ab = a.v[oa + 2]
                val br = b.v[ob]; val bg = b.v[ob + 1]; val bb = b.v[ob + 2]
                val ka = inkKind(ar, ag, ab); val kb = inkKind(br, bg, bb)
                if (ka != 0) inkA++
                if (kb != 0) inkB++
                if (ka == 0 && kb == 0) continue
                union++
                if (ka == 0 || kb == 0) {
                    // 一邊有筆畫、另一邊沒有，是圖案不同最可靠的訊號。
                    s += 62f
                    continue
                }
                overlap++
                // 不直接比 RGB 亮度（同一張牌的陰影會改變它），而是以色相差
                // 為主、亮度為輕微輔助；不同色類另加固定懲罰。
                val hue = abs((ar - ag) - (br - bg)) + abs((ag - ab) - (bg - bb))
                val light = abs((ar + ag + ab) - (br + bg + bb)) / 12
                s += min(70, hue + light).toFloat() + if (ka == kb) 0f else 26f
            }
            if (union < 8) continue
            val shapeMiss = 28f * (1f - overlap.toFloat() / union)
            val densityMiss = 18f * abs(inkA - inkB).toFloat() / max(1, max(inkA, inkB))
            best = min(best, s / union + shapeMiss + densityMiss)
        }
        return best + 18f * abs(ln(a.asp / b.asp))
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
            dark[i] = mx < 115 && g <= r + 15 && r < 100   // 排除深綠色的條子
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
            val len = rn.x1 - rn.x0
            if (len < 0.8f * unit || len > 1.15f * unit) continue
            if (cands.any { abs(it.y - rn.y) < 6 && abs(it.x0 - rn.x0) < 10 }) continue
            cands.add(rn)
        }

        val tiles = ArrayList<Tile>()
        for (c in cands) {
            // 找左緣框線所在的那一欄
            val ya = c.y + (0.11f * unit).toInt()
            val yb = min(h - 1, c.y + (0.5f * unit).toInt())   // 只看上半段：被壓住的牌左緣下半會被蓋掉
            var best = 0f; var bx = -1
            for (x in max(0, c.x0 - (0.15f * unit).toInt()) until c.x0 - 2) {
                if (x + 2 >= w) break
                var n = 0
                for (y in ya until yb) { val i = y * w + x; if (lm[i] || lm[i + 1] || lm[i + 2]) n++ }
                val f = n.toFloat() / max(1, yb - ya)
                if (f > best) { best = f; bx = x }
            }
            if (best < 0.5f || bx < 0) continue

            val left = bx; val top = c.y
            val right = left + wf; val bot = top + hf
            if (right >= w || bot >= h) continue

            // 是否被更上層的牌壓住：牌面內出現別張牌的「左上角」（上緣線＋從它左端往下的左緣線）。
            // 只看線不看角的話，「一」字、圓圈、筆畫的邊緣都會被誤認成別張牌（v: 一萬被當成被壓住）
            val ix0 = left + 8; val ix1 = right - 4
            val iy0 = top + 8; val iy1 = bot - 8
            var cov = false
            for (o in runs) {
                if (o.y < iy0 || o.y > iy1) continue
                val overlapW = min(o.x1, ix1) - max(o.x0, ix0)
                if (overlapW < 0.25f * unit) continue
                // 從左邊伸進來時看不到它的左緣，舊版只要有一小段上緣便直接判定
                // 為「被壓住」。盤面中央左側有同列牌邊與陰影時會因此誤判。只有
                // 足夠長、確實從牌外伸入的上緣才採信；其他情況仍走下面的角點驗證。
                if (o.x0 < left - 0.12f * unit && overlapW >= 0.55f * unit) { cov = true; break }
                val qa = o.y + 5; val qb = min(h - 1, o.y + (0.4f * unit).toInt())
                var bestC = 0f
                for (x in max(0, o.x0 - 16) until o.x0 - 1) {
                    if (x + 2 >= w) break
                    var n = 0
                    for (q in qa until qb) { val i = q * w + x; if (lm[i] || lm[i + 1] || lm[i + 2]) n++ }
                    bestC = max(bestC, n.toFloat() / max(1, qb - qa))
                }
                if (bestC >= 0.5f) { cov = true; break }
            }
            if (!cov) {
                // 從上方伸進來的牌：左緣線在牌面內，而且從牌面頂端就開始
                val head = (0.15f * unit).toInt()
                loop@ for (x in ix0 until ix1) {
                    var n = 0; var nh = 0
                    for (y in iy0 until iy1) if (lm[y * w + x]) { n++; if (y - iy0 < head) nh++ }
                    if (nh > 0.5f * head && n >= 0.5f * unit) { cov = true; break@loop }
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

            val feat = symFeature(px, w, left, top, right, bot)
            tiles.add(Tile(left, top, right, bot, cov, ln, rnb, feat))
        }

        // 牌面網格、壓在上面的牌、看得到的範圍
        for (t in tiles) t.face = feature(px, w, t.l, t.t, t.r, t.b, GW, GH)
        for ((i, t) in tiles.withIndex()) {
            val vis = BooleanArray(GW * GH) { true }
            for ((j, o) in tiles.withIndex()) {
                if (i == j) continue
                // coverers 不是「所有矩形有交集的牌」：只有 Vision 已確認 t 被壓住時，
                // 下方進入 t 的牌才可能是它的解鎖條件。避免把只是相鄰／有投影的牌
                // 誤當成必須先移走的覆蓋物。
                if (t.covered && o.t > t.t + 5 && o.t < t.b && o.l < t.r && o.r > t.l) {
                    t.coverers.add(j)
                    val fw = (t.r - t.l).toFloat(); val fh = (t.b - t.t).toFloat()
                    val x0 = ((max(o.l, t.l) - t.l) * GW / fw).toInt() - 1
                    val x1 = ((min(o.r, t.r) - t.l) * GW / fw).toInt() + 1
                    val y0 = ((o.t - t.t) * GH / fh).toInt() - 1
                    for (y in max(0, y0) until GH) for (x in max(0, x0) until min(GW, x1)) vis[y * GW + x] = false
                }
            }
            t.vis = vis
        }

        return Analysis(w, h, unit, tiles, readTray(px, w, h))
    }

    const val GW = 32
    const val GH = 40

    /** 托盤：4 格，位於 x 190~530、y 152~262（寬 720 座標）。 */
    private fun readTray(px: IntArray, w: Int, h: Int): List<TraySlot> {
        val out = ArrayList<TraySlot>()
        if (h < 262) return out
        for (k in 0 until 4) {
            val x0 = 190 + 85 * k
            val f = symFeature(px, w, x0, 152, x0 + 85, 262) ?: continue
            out.add(TraySlot(k, f))
        }
        return out
    }

    private fun isInk(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        // 背景、內陰影與淺灰高光都不是牌面符號。若把它們算進去，外框會主導
        // 裁切結果，所有牌的特徵都會變得很像。
        return !(mn > 150 && mx - mn < 100)
    }

    /** 在區域內找牌面（米白色範圍），再找圖案的外框，裁出圖案縮成 16x16。 */
    private fun symFeature(px: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Feat? {
        val rw = x1 - x0; val rh = y1 - y0
        if (rw < 20 || rh < 20) return null
        val rowC = IntArray(rh); val colC = IntArray(rw)
        var total = 0
        for (y in 0 until rh) for (x in 0 until rw) {
            if (isCream(px[(y0 + y) * w + x0 + x])) { rowC[y]++; colC[x]++; total++ }
        }
        if (total < 0.3f * rw * rh) return null
        val ys = rowC.indices.filter { rowC[it] > 0.3f * rw }
        val xs = colC.indices.filter { colC[it] > 0.3f * rh }
        if (ys.size < 10 || xs.size < 10) return null
        val fy0 = ys.first(); val fy1 = ys.last(); val fx0 = xs.first(); val fx1 = xs.last()
        val fh = fy1 - fy0; val fw = fx1 - fx0
        // 排除白牌外框與紅色側邊陰影；符號即使偏邊也仍保留九成左右的內部。
        val ix0 = x0 + fx0 + (0.10f * fw).toInt(); val ix1 = x0 + fx1 - (0.10f * fw).toInt()
        val iy0 = y0 + fy0 + (0.10f * fh).toInt(); val iy1 = y0 + fy1 - (0.10f * fh).toInt()
        val iw = ix1 - ix0; val ih = iy1 - iy0
        if (iw < 10 || ih < 10) return null

        val inkRow = IntArray(ih); val inkCol = IntArray(iw)
        for (y in 0 until ih) for (x in 0 until iw) {
            if (isInk(px[(iy0 + y) * w + ix0 + x])) { inkRow[y]++; inkCol[x]++ }
        }
        val ry = inkRow.indices.filter { inkRow[it] > 0.03f * iw }
        val rx = inkCol.indices.filter { inkCol[it] > 0.03f * ih }
        if (ry.size < 3 || rx.size < 3) return null
        val sx0 = ix0 + rx.first(); val sx1 = ix0 + rx.last() + 1
        val sy0 = iy0 + ry.first(); val sy1 = iy0 + ry.last() + 1
        val v = feature(px, w, sx0, sy0, sx1, sy1, 16, 16)
        return Feat(v, (sx1 - sx0).toFloat() / (sy1 - sy0))
    }

    /** 區域平均縮成 gw x gh 的 RGB。 */
    private fun feature(px: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int, gw: Int, gh: Int): IntArray {
        val f = IntArray(gw * gh * 3)
        val bw = max(1, x1 - x0); val bh = max(1, y1 - y0)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val sx0 = x0 + gx * bw / gw; val sx1 = max(sx0 + 1, x0 + (gx + 1) * bw / gw)
            val sy0 = y0 + gy * bh / gh; val sy1 = max(sy0 + 1, y0 + (gy + 1) * bh / gh)
            var r = 0; var gg = 0; var b = 0; var n = 0
            for (y in sy0 until sy1) for (x in sx0 until sx1) {
                val c = px[y * w + x]
                r += (c shr 16) and 255; gg += (c shr 8) and 255; b += c and 255; n++
            }
            val o = (gy * gw + gx) * 3
            f[o] = r / n; f[o + 1] = gg / n; f[o + 2] = b / n
        }
        return f
    }
}
