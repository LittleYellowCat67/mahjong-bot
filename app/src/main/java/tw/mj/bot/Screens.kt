package tw.mj.bot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 非盤面畫面的按鈕偵測（純 Kotlin，可在 JVM 測試）。座標一律以寬 720 的分析畫面為準。
 *
 * 依據：測試者 2026-12-04 的截圖（Out of space 彈窗、Brilliant! 結果畫面、Daily Victories、首頁）
 * 與 log 中存下的彈窗畫面。顏色取樣（720×1600）：
 * - 綠色主按鈕（Revive、結果畫面的「Level N」、OK）：RGB 約 (46–88, 129–168, 41–60)
 * - Restart：棕褐色 (222–242, 166–187, 109–121)；彈窗底色 (254, 230, 194) 不算
 * - 首頁「Level N」：橘紅漸層 (181, 66, 5) → (248, 139, 22)
 * - Revive 右上角的「Free」標籤：紅色 (189–203, 45–54, 16–37)
 *
 * v2.0 的 Out of space 處理一律點 (360, 1090)，但 Restart 實際範圍是 y≈957–1075，
 * 1090 落在按鈕下方的彈窗底色上 → 沒有反應（測試者回報「revive 沒有按下來」時 bot 正卡在這裡）。
 * v2.1 改成依顏色找出按鈕實際位置再點中心。
 */
object Screens {
    class Button(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        val cx: Int get() = (x0 + x1) / 2
        val cy: Int get() = (y0 + y1) / 2
        val w: Int get() = x1 - x0
        val h: Int get() = y1 - y0
        override fun toString() = "($x0,$y0)-($x1,$y1)"
    }

    class OutOfSpace(val revive: Button, val restart: Button, val free: Boolean, val freePx: Int)

    enum class Kind { GREEN, ORANGE }
    class Primary(val kind: Kind, val b: Button)

    fun green(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return g >= 110 && g - r >= 45 && g - b >= 60 }
    fun tan(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return r >= 210 && g in 150..200 && b in 95..140 && r - b >= 90 }
    fun orange(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return r >= 150 && g >= 50 && r - g >= 70 && b <= 60 && r - b >= 140 }
    fun red(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return r >= 160 && g <= 80 && b <= 70 && r - g >= 100 }

    /**
     * 找出寬的實心按鈕：逐列計算符合顏色的像素（每 2 px 取樣），一列「像按鈕」= 數量 ≥ minW 的 55%
     * 且最左到最右 ≥ minW（按鈕上的白字會讓數量變少，但跨度不變）。連續的列（容許 6 列中斷）組成一個按鈕。
     */
    fun findButtons(img: Img, pred: (Int) -> Boolean, yFrom: Int, yTo: Int, minW: Int = 300, minH: Int = 60): List<Button> {
        val out = ArrayList<Button>()
        var y0 = -1; var lastOk = -1
        val xs0 = ArrayList<Int>(); val xs1 = ArrayList<Int>()
        fun close() {
            if (y0 >= 0 && lastOk - y0 + 1 >= minH && xs0.isNotEmpty()) {
                xs0.sort(); xs1.sort()
                out.add(Button(xs0[xs0.size / 2], y0, xs1[xs1.size / 2], lastOk))
            }
            y0 = -1; xs0.clear(); xs1.clear()
        }
        val yEnd = minOf(yTo, img.h - 1)
        for (y in maxOf(0, yFrom)..yEnd) {
            var cnt = 0; var first = -1; var last = -1
            var x = 0
            val row = y * img.w
            while (x < img.w) {
                if (pred(img.px[row + x])) { cnt += 2; if (first < 0) first = x; last = x }
                x += 2
            }
            val ok = cnt >= minW * 0.55f && last - first >= minW
            if (ok) {
                if (y0 < 0) y0 = y
                lastOk = y
                xs0.add(first); xs1.add(last)
            } else if (y0 >= 0 && y - lastOk > 6) close()
        }
        close()
        return out
    }

    /** Out of space 彈窗：綠色 Revive 正下方緊接著棕褐色 Restart（兩者同寬、置中）。 */
    fun outOfSpace(img: Img): OutOfSpace? {
        val greens = findButtons(img, ::green, img.h / 3, img.h * 5 / 6, minH = 70)
        if (greens.isEmpty()) return null
        val tans = findButtons(img, ::tan, img.h / 3, img.h * 5 / 6, minH = 70)
        for (g in greens) {
            val t = tans.firstOrNull { it.y0 - g.y1 in 0..90 && kotlin.math.abs(it.cx - g.cx) <= 40 && it.w >= g.w * 0.8f && it.w <= g.w * 1.25f } ?: continue
            // v2.7：按鈕左右兩側要是彈窗的米色底（254,230,194）。log 085739 #463 過關後的轉盤畫面（綠「Collect x3」＋
            // 橘「Collect」，黑底）被當成 Out of space，按了「Restart」而且算成一次重開。
            if (!creamAt(img, g.x0 - 25, g.cy) || !creamAt(img, g.x1 + 25, g.cy)) continue
            // Free 標籤：Revive 右上角
            var free = 0
            for (y in maxOf(0, g.y0 - 40)..minOf(img.h - 1, g.y0 + 40)) for (x in maxOf(0, g.x1 - 70)..minOf(img.w - 1, g.x1 + 45))
                if (red(img.px[y * img.w + x])) free++
            return OutOfSpace(g, t, free >= 120, free)
        }
        return null
    }

    private fun creamAt(img: Img, x: Int, y: Int): Boolean {
        if (x !in 0 until img.w || y !in 0 until img.h) return false
        val c = img.px[y * img.w + x]
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return r > 225 && g > 200 && b > 160 && r - b in 25..90
    }

    /**
     * v2.7：首頁（主畫面：Vita MAHJONG × Kung Fu Panda 木門背景）。只有首頁的「Level N」是畫面下方 3/4 以下的橘色大按鈕
     * （實測 y 1265～1377）；過關畫面的「Level N」是綠色、在 y≈1140。畫面上不能有關卡托盤。
     */
    fun isHome(img: Img): Boolean {
        val p = primaryButton(img) ?: return false
        return p.kind == Kind.ORANGE && p.b.y0 >= img.h * 0.74f && !Vision.trayVisible(img)
    }

    // ---------------------------------------------------------------------------------------------------------
    // v2.9：畫面分類（使用者 12/07：「增加識別主畫面、廣告、遊戲內」）。
    //  - 首頁按系統返回鍵會跳出「Quit / Are you sure you want to quit?」：只能點右上角 X，絕不按 Quit。
    //  - 關卡右上角選單（Options）：重開本關用的綠色「Restart」在右下角 (565,1307)。

    enum class Scene(val label: String) {
        BLACK("全黑（受保護的廣告）"), OOS("Out of space"), QUIT("離開遊戲對話框"), OPTIONS("關卡選單"),
        HOME("首頁"), LEVEL("關卡"), RESULT("結果畫面"), POPUP("遊戲彈窗"), OTHER("其他（廣告或不認得）")
    }

    /** 深紅色（Quit 按鈕下半部 R 只有 140～158，[red] 的 160 門檻抓不到） */
    fun deepRed(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return r >= 120 && g <= 70 && b <= 60 && r - g >= 90 }
    /** 遊戲對話框的米色底（實測 (254,230,194)、(255,241,200)） */
    fun cream(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return r >= 238 && g in 212..252 && b in 165..222 && r - b >= 30 }

    private fun creamFrac(img: Img, x0: Int, y0: Int, x1: Int, y1: Int): Float {
        var n = 0; var k = 0
        var y = max(0, y0)
        while (y < min(img.h, y1)) { var x = max(0, x0); while (x < min(img.w, x1)) { n++; if (cream(img.c(x, y))) k++; x += 6 }; y += 6 }
        return if (n == 0) 0f else k.toFloat() / n
    }

    /**
     * 首頁的「Quit / Are you sure you want to quit?」：米色對話框、中間一個深紅色寬按鈕（Quit，實測 (132,848)-(584,960)）、
     * 右上角紅色圓形 X。回傳 X 的位置（只會點它）。
     */
    fun quitDialog(img: Img): AdX.Hit? {
        val sc = img.h / 1600f
        val btn = findButtons(img, ::deepRed, (img.h * 0.42f).toInt(), (img.h * 0.72f).toInt(), minW = 300, minH = (70 * sc).toInt())
        if (btn.size != 1) return null
        val b = btn[0]
        if (abs(b.cx - img.w / 2) > img.w / 10 || b.w < img.w * 0.45f || b.w > img.w * 0.75f || b.h > 160 * sc) return null
        // 按鈕上方是米色的對話框（問句的背景）
        if (creamFrac(img, (img.w * 0.12f).toInt(), b.y0 - (200 * sc).toInt(), (img.w * 0.88f).toInt(), b.y0 - (20 * sc).toInt()) < 0.6f) return null
        return dialogClose(img)
    }

    /**
     * 關卡右上角選單（Options）：米色的大對話框、右上角紅色 X（實測 (662,253)）、右下角小的綠色「Restart」
     * （實測 (498,1273)-(632,1334)）。回傳 X 和 Restart 的位置。
     */
    class Options(val close: AdX.Hit, val restart: Button)
    fun options(img: Img): Options? {
        val sc = img.h / 1600f
        val g = findButtons(img, ::green, (img.h * 0.74f).toInt(), (img.h * 0.88f).toInt(), minW = (100 * sc).toInt(), minH = (40 * sc).toInt())
            .filter { it.w < img.w * 0.3f && it.cx > img.w * 0.6f }
        if (g.size != 1) return null
        if (creamFrac(img, (img.w * 0.12f).toInt(), (img.h * 0.62f).toInt(), (img.w * 0.62f).toInt(), (img.h * 0.78f).toInt()) < 0.6f) return null
        val x = AdX.find(img, listOf(intArrayOf(img.w / 2, (img.h * 0.08f).toInt(), img.w, (img.h * 0.25f).toInt()))) ?: return null
        return Options(x, g[0])
    }

    /** v2.9：目前是哪一種畫面（順序很重要：先看彈窗，再看底下的畫面） */
    fun scene(img: Img): Scene {
        if (AdX.blackout(img)) return Scene.BLACK
        if (outOfSpace(img) != null) return Scene.OOS
        if (quitDialog(img) != null) return Scene.QUIT
        if (options(img) != null) return Scene.OPTIONS
        if (isHome(img)) return Scene.HOME
        if (Vision.trayVisible(img)) return Scene.LEVEL
        if (primaryButton(img) != null) return Scene.RESULT
        if (dialogClose(img) != null) return Scene.POPUP
        return Scene.OTHER
    }

    /** v2.7：首頁或過關畫面上的關卡編號（讀不到 null） */
    fun levelNumber(img: Img): Int? = primaryButton(img)?.let { LevelOcr.read(img, it.b) }

    /**
     * v2.7：遊戲彈窗（例如「Are you enjoying Vita Mahjong? / Rate Us」）右上角的紅色圓形 X。只找畫面中段
     * （y 15%～60%），絕不點「Rate Us」等按鈕。
     */
    fun dialogClose(img: Img, avoid: List<Pair<Int, Int>> = emptyList()): AdX.Hit? {
        val y0 = (img.h * 0.15f).toInt(); val y1 = (img.h * 0.60f).toInt()
        return AdX.find(img, listOf(intArrayOf(img.w / 2, y0, img.w, y1)), avoid)
    }

    /**
     * 過關後的畫面（Brilliant! 結果、Daily Victories、首頁）只有一個主要按鈕：畫面下半部唯一的寬綠色或橘色按鈕。
     * 有兩個以上候選、或同時出現棕褐色按鈕（可能是彈窗的次要選項）時不回傳，避免點錯。
     */
    fun primaryButton(img: Img): Primary? {
        if (outOfSpace(img) != null) return null
        val yFrom = img.h * 9 / 16; val yTo = img.h * 15 / 16
        val g = findButtons(img, ::green, yFrom, yTo, minH = 70)
        val o = findButtons(img, ::orange, yFrom, yTo, minH = 70)
        val all = g.map { Primary(Kind.GREEN, it) } + o.map { Primary(Kind.ORANGE, it) }
        if (all.size != 1) return null
        val p = all[0]
        if (p.b.h > 200 || p.b.w > img.w * 0.85f) return null       // 太大：不是按鈕（例如整片背景）
        // v2.9（使用者 12/07 首頁截圖：門上的紙窗被光照亮，在 y 900～973 被當成棕褐色按鈕 → 首頁的 Level 13 被丟掉，
        // 同步關卡一直找不到首頁）：只有緊鄰主要按鈕（上下 220 px 內）的棕褐色按鈕才算彈窗的次要選項
        val near = (220 * img.h / 1600f).toInt()
        if (findButtons(img, ::tan, yFrom, yTo, minH = 60).any { it.y1 >= p.b.y0 - near && it.y0 <= p.b.y1 + near }) return null
        return p
    }
}
