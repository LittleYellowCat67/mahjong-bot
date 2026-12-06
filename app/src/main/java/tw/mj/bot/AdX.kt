package tw.mj.bot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v1.63: finds an ad's close "X" in the screen corners from pixels alone (ads drawn in a WebView / video often have
 * no accessibility label). Pure Kotlin so it can be tested on the JVM.
 *
 * An X is: four equally bright (or equally dark) diagonal arms meeting in the middle, while the horizontal and
 * vertical lines through the same middle are background. A "+" (the game's buy-coins button), digits of a countdown,
 * ">>" arrows, text and photos fail at least one of these tests.
 */
object AdX {
    data class Hit(val x: Int, val y: Int, val r: Int, val score: Float, val contrast: Int)

    private fun lum(c: Int) = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000

    /** the only places an X is looked for (user's rule: corners only, never the middle of the screen) */
    fun corners(w: Int, h: Int): List<IntArray> {
        val s = w / 1080f
        val cw = (300 * s).toInt(); val ch = (330 * s).toInt()
        val top = (40 * s).toInt(); val bot = h - (25 * s).toInt()
        return listOf(
            intArrayOf(0, top, cw, top + ch), intArrayOf(w - cw, top, w, top + ch),            // top corners first
            intArrayOf(0, bot - ch, cw, bot), intArrayOf(w - cw, bot - ch, w, bot))
    }

    private val DIAG = arrayOf(intArrayOf(1, 1), intArrayOf(-1, 1), intArrayOf(1, -1), intArrayOf(-1, -1))
    private val AXIS = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
    private val ARM_T = floatArrayOf(0.25f, 0.42f, 0.58f, 0.75f)     // along a diagonal, in units of r
    private val AX_T = floatArrayOf(0.5f, 0.68f, 0.86f)              // along an axis (≥ 0.35 r away from the arms)

    /** score of an X of half-size r centred at (cx, cy); 0 = not an X */
    fun score(img: Img, cx: Int, cy: Int, r: Int): Pair<Float, Int> {
        val L = { x: Float, y: Float -> lum(img.c(x.roundToInt(), y.roundToInt())) }
        val d = 0.7071f * r
        val arm = FloatArray(4); var dMin = 255; var dMax = 0
        for (k in 0 until 4) {
            var sum = 0
            for (t in ARM_T) { val v = L(cx + DIAG[k][0] * t * d, cy + DIAG[k][1] * t * d); sum += v; if (v < dMin) dMin = v; if (v > dMax) dMax = v }
            arm[k] = sum / ARM_T.size.toFloat()
        }
        val ax = FloatArray(4); var aMin = 255; var aMax = 0
        for (k in 0 until 4) {
            var sum = 0
            for (t in AX_T) { val v = L(cx + AXIS[k][0] * t * r, cy + AXIS[k][1] * t * r); sum += v; if (v < aMin) aMin = v; if (v > aMax) aMax = v }
            ax[k] = sum / AX_T.size.toFloat()
        }
        val ld = arm.average().toFloat(); val lb = ax.average().toFloat()
        val c = ld - lb; val ac = abs(c)
        if (ac < 55f) return 0f to 0
        val sg = if (c > 0) 1f else -1f
        // every arm clearly stroke, every axis arm clearly background
        if (arm.any { sg * (it - lb) < 0.65f * ac }) return 0f to 0
        if (ax.any { abs(it - lb) > 0.28f * ac }) return 0f to 0
        // strokes even, background even
        if (dMax - dMin > 0.6f * ac || aMax - aMin > 0.6f * ac) return 0f to 0
        // the centre is stroke too (arms meet)
        if (sg * (L(cx.toFloat(), cy.toFloat()) - lb) < 0.6f * ac) return 0f to 0
        // the arms end: just past the tips is NOT stroke on at least 3 of 4 (a long diagonal stripe goes on)
        val tipT = 1.25f * d
        val ends = DIAG.count { dd -> sg * (L(cx + dd[0] * tipT, cy + dd[1] * tipT) - lb) < 0.5f * ac }
        if (ends < 3) return 0f to 0
        val spread = (dMax - dMin) + (aMax - aMin)
        return (ac - 0.5f * spread + 3f * ends) to ac.toInt()
    }

    /**
     * Best X in [regions] (default: the four corners). [avoid] = spots already tapped without effect.
     */
    fun find(img: Img, regions: List<IntArray> = corners(img.w, img.h), avoid: List<Pair<Int, Int>> = emptyList(), log: StringBuilder? = null): Hit? {
        val s = img.w / 1080f
        val radii = intArrayOf(11, 15, 20, 26, 33, 42).map { max(6, (it * s).roundToInt()) }
        // v2.8（12/06 17:34 AppLovin「Top Lords」結束畫面）：X 的筆畫只有 2～3 px 粗、中心在 (667,110)，評分只在
        // x=667 那一格成立（差 1 px 就落到筆畫外）。舊版每 2 px 一格（x 都是偶數）→ 永遠找不到，只能等返回鍵。
        // 改成逐像素搜尋（約多 3～4 倍時間，720 寬仍在數十 ms 內；只在廣告中執行）。
        // 曾試過「筆畫取 3×3 鄰域極值」：會把中文字（廣、告、關）和 Google Play 字樣當成 X，所以不用。
        val step = 1
        val near = (45 * s).toInt()
        var best: Hit? = null
        for (rg in regions) {
            var cy = rg[1]
            while (cy < rg[3]) {
                var cx = rg[0]
                while (cx < rg[2]) {
                    if (avoid.none { abs(it.first - cx) < near && abs(it.second - cy) < near }) {
                        val lc = lum(img.c(cx, cy))
                        for (r in radii) {
                            val m = (1.3f * r).toInt()
                            if (cx - m < 0 || cy - m < 0 || cx + m >= img.w || cy + m >= img.h) continue
                            // cheap pre-check: centre differs from a point on the axis
                            if (abs(lc - lum(img.c(cx + (0.68f * r).toInt(), cy))) < 45) continue
                            val (sc, con) = score(img, cx, cy, r)
                            if (sc > 0f && (best == null || sc > best.score)) best = Hit(cx, cy, r, sc, con)
                        }
                    }
                    cx += step
                }
                cy += step
            }
        }
        log?.append("adX: ${best?.let { "x=${it.x} y=${it.y} r=${it.r} score=%.0f contrast=${it.contrast}".format(it.score) } ?: "none"}\n")
        return best?.takeIf { it.score >= 50f }
    }

    // ---------------------------------------------------------------------------------------------------------
    // v2.8：受保護的廣告視窗（FLAG_SECURE）在螢幕擷取裡是全黑的。12/06 17:42 和 18:01 的 Meta（Facebook Audience
    // Network）廣告：活動事件已經說「遊戲在前景」，截圖卻一直是黑的（只看得到我們自己的懸浮面板和控制列），
    // bot 當成「非關卡畫面」等了 4～5 分鐘。遊戲自己的畫面（關卡、首頁、結果、彈窗）中間從來不是全黑。

    /** 畫面中段（高 20%～85%，避開上方資訊面板與下方控制列）幾乎全黑 → 受保護的視窗（廣告）蓋在上面 */
    fun blackout(img: Img): Boolean {
        val y0 = (img.h * 0.20f).toInt(); val y1 = (img.h * 0.85f).toInt()
        val sy = max(2, img.h / 200); val sx = max(2, img.w / 90)
        var n = 0; var dark = 0
        var y = y0
        while (y < y1) {
            var x = sx / 2
            while (x < img.w) { n++; if (lum(img.c(x, y)) < 16) dark++; x += sx }
            y += sy
        }
        return n > 0 && dark >= n * 0.985f
    }

    /**
     * Meta 廣告的「Close Ad」位置（兩段 log 的節點都是 [612,81][720,135]，720×1600）：畫面全黑、節點也讀不到時盲點這裡。
     * 遊戲關卡畫面的同一位置是右上角的選單鈕（只會打開選單，不會造成損失）。
     */
    fun blindClose(w: Int, h: Int): Pair<Int, Int> = (w * 666 / 720) to (h * 108 / 1600)

    // ---------------------------------------------------------------------------------------------------------
    // v2.6：「▶|」跳過圖示（AppLovin 左上角圓形「▶|」、「▶| Google Play」膠囊、Unity「開啟商店 ▶|」）。
    // 12/05 的 log：這個圖示常常沒有無障礙節點（或節點只有 10 px 高、位置偏右），幾秒後就自動隱藏；
    // 舊版只會找「X」，所以 bot 在廣告裡空轉到使用者手動重開。這裡直接從像素找：
    //   實心向右三角形（左邊是底、右邊是尖）＋右邊一條同高的直線，周圍是均勻的底色。
    // 只在畫面最上方的左右兩側找（和 X 一樣不碰畫面中間）。純 Kotlin，可在 JVM 測試。

    /** 找「▶|」的範圍：畫面上方 2%～14%，左邊 42% 與右邊 42%（中間不找） */
    fun skipRegions(w: Int, h: Int): List<IntArray> {
        val top = (h * 0.02f).toInt(); val bot = (h * 0.14f).toInt()
        val side = (w * 0.42f).toInt()
        return listOf(intArrayOf(0, top, side, bot), intArrayOf(w - side, top, w, bot))
    }

    /** 圖示的高度（px），依寬 720 的實機量到的 12～16 px 換算，多留一點範圍 */
    private fun skipSizes(w: Int): IntArray {
        val s = w / 720f
        return intArrayOf(10, 12, 14, 16, 19, 22).map { max(8, (it * s).roundToInt()) }.distinct().toIntArray()
    }

    /** 直線（|）左緣相對三角形底邊的距離（單位：圖示高度）：實機量到 1.0～1.17 */
    private val BAR_AT = floatArrayOf(0.88f, 1.0f, 1.12f)

    /**
     * 以三角形底邊 x0、中線 cy、圖示高度 hh、直線位置 b 評分；0 = 不是「▶|」。
     * 前景點：三角形內部 6 點＋直線 3 點；背景點：底邊左側、斜邊外側、上下方、三角形尖端與直線之間、直線上下與右側。
     */
    fun skipScore(img: Img, x0: Int, cy: Int, hh: Int, b: Float): Pair<Float, Int> {
        val h = hh.toFloat()
        fun L(dx: Float, dy: Float) = lum(img.c((x0 + dx * h).roundToInt(), (cy + dy * h).roundToInt()))
        val bw = max(0.12f, 1.6f / h)                  // 直線寬（至少約 1.6 px）
        val xb = b + bw / 2f
        val fgPts = floatArrayOf(0.12f, 0f, 0.12f, -0.27f, 0.12f, 0.27f, 0.32f, 0f, 0.32f, -0.11f, 0.32f, 0.11f,
            xb, 0f, xb, -0.3f, xb, 0.3f)
        val gapX = (0.62f + b) / 2f
        val bgPts = floatArrayOf(-0.38f, 0f, -0.38f, -0.3f, -0.38f, 0.3f,
            0.46f, -0.38f, 0.46f, 0.38f, 0.2f, -0.52f, 0.2f, 0.52f,
            0.15f, -0.82f, 0.15f, 0.82f,
            gapX, -0.3f, gapX, 0.3f,
            xb, -0.85f, xb, 0.85f,
            b + bw + 0.32f, 0f)
        var fs = 0; var fMin = 255; var fMax = 0
        var i = 0
        while (i < fgPts.size) { val v = L(fgPts[i], fgPts[i + 1]); fs += v; if (v < fMin) fMin = v; if (v > fMax) fMax = v; i += 2 }
        var bs = 0; var bMin = 255; var bMax = 0
        i = 0
        while (i < bgPts.size) { val v = L(bgPts[i], bgPts[i + 1]); bs += v; if (v < bMin) bMin = v; if (v > bMax) bMax = v; i += 2 }
        val fg = fs / (fgPts.size / 2f); val bg = bs / (bgPts.size / 2f)
        val c = fg - bg; val ac = abs(c)
        // 實機看到的「▶|」都是白色圖示（深色圓底、淺灰膠囊、Unity 深色膠囊）：只找亮的圖示
        if (c < 45f || fg < 190f) return 0f to 0
        // 每個前景點都明顯是筆畫、每個背景點都接近底色
        if (fMin - bg < 0.6f * ac) return 0f to 0
        if (bMax - bg > 0.35f * ac || bg - bMin > 0.35f * ac) return 0f to 0
        // 筆畫本身也要均勻（照片、漸層通常不均勻）
        if (fMax - fMin > 0.55f * ac) return 0f to 0
        val spread = (fMax - fMin) + (bMax - bMin)
        return (ac - 0.5f * spread) to ac.toInt()
    }

    /**
     * 找「▶|」，回傳點擊位置（圖示中心）。[avoid] = 已經點過沒反應、或點了會開商店的位置。
     * 和 [find] 一樣的 Hit：x、y 是點擊位置，r 是圖示高度的一半。
     */
    fun findSkip(img: Img, regions: List<IntArray> = skipRegions(img.w, img.h), avoid: List<Pair<Int, Int>> = emptyList(), log: StringBuilder? = null): Hit? {
        val near = max(20, img.w / 24)
        var best: Hit? = null
        for (hh in skipSizes(img.w)) {
            val pre = max(1, (0.12f * hh).roundToInt()); val left = max(2, (0.38f * hh).roundToInt())
            for (rg in regions) {
                val y0 = max(rg[1], hh); val y1 = min(rg[3], img.h - hh)
                val x0s = max(rg[0], left + 1); val x1s = min(rg[2], img.w - 2 * hh)
                for (cy in y0 until y1) {
                    val row = cy * img.w
                    for (x0 in x0s until x1s) {
                        // 便宜的預先檢查：三角形內部和底邊左側要明顯不同
                        if (abs(lum(img.px[row + x0 + pre]) - lum(img.px[row + x0 - left])) < 45) continue
                        for (b in BAR_AT) {
                            val (sc, con) = skipScore(img, x0, cy, hh, b)
                            if (sc <= 0f) continue
                            val tx = x0 + ((b + 0.1f) * hh / 2f).roundToInt(); val ty = cy
                            if (avoid.any { abs(it.first - tx) < near && abs(it.second - ty) < near }) continue
                            if (best == null || sc > best.score) best = Hit(tx, ty, hh / 2, sc, con)
                        }
                    }
                }
            }
        }
        log?.append("adSkip: ${best?.let { "x=${it.x} y=${it.y} h=${it.r * 2} score=%.0f contrast=${it.contrast}".format(it.score) } ?: "none"}\n")
        return best?.takeIf { it.score >= 30f }
    }
}
