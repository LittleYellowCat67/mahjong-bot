package tw.mj.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.hypot

/**
 * v2.6：廣告跳過圖示「▶|」的像素偵測（[AdX.findSkip]）、角落 X（[AdX.find]）與 [AdRules]。
 * 真實畫面：12/05 log 232941 存下的廣告截圖（半解析度，測試時放大 2 倍模擬實機 720x1600）。
 */
class AdXTest {
    private fun canvas(w: Int, h: Int, bg: Int) = Img(w, h, IntArray(w * h) { bg })
    private fun fill(img: Img, inside: (Int, Int) -> Boolean, x0: Int, y0: Int, x1: Int, y1: Int, c: Int) {
        for (y in maxOf(0, y0)..minOf(img.h - 1, y1)) for (x in maxOf(0, x0)..minOf(img.w - 1, x1)) if (inside(x, y)) img.px[y * img.w + x] = c
    }
    private fun disc(img: Img, cx: Int, cy: Int, r: Int, c: Int) =
        fill(img, { x, y -> hypot((x - cx).toDouble(), (y - cy).toDouble()) <= r }, cx - r, cy - r, cx + r, cy + r, c)
    private fun rect(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, c: Int) = fill(img, { _, _ -> true }, x0, y0, x1, y1, c)
    /** 實心向右三角形：底邊在 x0、高 h、尖端在 x0 + 0.62h */
    private fun tri(img: Img, x0: Int, cy: Int, h: Int, c: Int) {
        val a = 0.62 * h
        fill(img, { x, y -> val t = x - x0; t >= 0 && t <= a && abs(y - cy) <= h / 2.0 * (1 - t / a) }, x0, cy - h, x0 + h, cy + h, c)
    }
    /** 「▶|」：三角形＋右邊一條直線（直線左緣距底邊 [b]h，寬 [bw] px） */
    private fun skipGlyph(img: Img, x0: Int, cy: Int, h: Int, c: Int, b: Double = 1.0, bw: Int = maxOf(2, h / 6)) {
        tri(img, x0, cy, h, c)
        val bx = x0 + (b * h).toInt()
        rect(img, bx, cy - h / 2, bx + bw - 1, cy + h / 2, c)
    }
    private fun noise(img: Img, seed: Int, cell: Int = 24) {
        val rnd = java.util.Random(seed.toLong())
        for (by in 0 until img.h step cell) for (bx in 0 until img.w step cell) {
            val c = (0xFF shl 24) or (rnd.nextInt(256) shl 16) or (rnd.nextInt(256) shl 8) or rnd.nextInt(256)
            rect(img, bx, by, bx + cell - 1, by + cell - 1, c)
        }
    }
    private val WHITE = 0xFFFFFFFF.toInt(); private val BLACK = 0xFF000000.toInt()

    private fun near(h: AdX.Hit?, x: Int, y: Int, tol: Int = 8) =
        assertTrue("expected near ($x,$y), got ${h?.let { "(${it.x},${it.y})" }}", h != null && abs(h.x - x) <= tol && abs(h.y - y) <= tol)

    // ---------- 合成畫面

    @Test fun appLovinIconOnBlack() {
        val img = canvas(720, 1600, BLACK)
        disc(img, 52, 108, 22, 0xFF141414.toInt())
        skipGlyph(img, 45, 108, 14, WHITE)
        near(AdX.findSkip(img), 52, 108)
    }

    @Test fun lightPillWithText() {
        val img = canvas(720, 1600, 0xFFD8E0E6.toInt())
        rect(img, 28, 84, 160, 121, 0xFFBCBCBC.toInt())      // 淺灰膠囊（亮度約 188）
        skipGlyph(img, 38, 102, 12, 0xFFFAFAFA.toInt())
        // 右邊的「Google Play」字樣（白色細條）
        for (k in 0 until 8) rect(img, 70 + k * 10, 96, 72 + k * 10, 108, 0xFFF0F0F0.toInt())
        near(AdX.findSkip(img), 45, 102)
    }

    @Test fun unityDarkPillTopRight() {
        val img = canvas(720, 1600, 0xFF203048.toInt())
        rect(img, 565, 62, 675, 108, 0xFF323232.toInt())
        skipGlyph(img, 658, 85, 13, WHITE)
        near(AdX.findSkip(img), 665, 85)
    }

    @Test fun scalesWith1080Screens() {
        val img = canvas(1080, 2400, BLACK)
        disc(img, 80, 160, 33, 0xFF181818.toInt())
        skipGlyph(img, 69, 160, 21, WHITE)
        near(AdX.findSkip(img), 80, 160, 10)
    }

    @Test fun barPositionVariants() {
        for (b in listOf(0.9, 1.0, 1.15)) {
            val img = canvas(720, 1600, BLACK)
            skipGlyph(img, 60, 110, 14, WHITE, b = b)
            assertNotNull("bar at ${b}h", AdX.findSkip(img))
        }
    }

    @Test fun playTriangleAloneIsNotSkip() {
        val img = canvas(720, 1600, BLACK)
        tri(img, 60, 110, 14, WHITE)
        assertNull(AdX.findSkip(img))
    }

    @Test fun pauseBarsAreNotSkip() {
        val img = canvas(720, 1600, BLACK)
        rect(img, 60, 103, 63, 117, WHITE); rect(img, 68, 103, 71, 117, WHITE)
        assertNull(AdX.findSkip(img))
    }

    @Test fun outlineTriangleIsNotSkip() {
        val img = canvas(720, 1600, BLACK)
        skipGlyph(img, 60, 110, 16, WHITE)
        tri(img, 63, 110, 9, BLACK)                // 挖空：只剩外框
        assertNull(AdX.findSkip(img))
    }

    @Test fun darkGlyphOnLightIsIgnored() {
        // 實機的「▶|」都是白色；深色的三角形（例如遊戲裡的圖示）不找
        val img = canvas(720, 1600, 0xFFF0F0F0.toInt())
        skipGlyph(img, 60, 110, 14, 0xFF202020.toInt())
        assertNull(AdX.findSkip(img))
    }

    @Test fun middleOfScreenIsIgnored() {
        val img = canvas(720, 1600, BLACK)
        skipGlyph(img, 350, 800, 14, WHITE)
        skipGlyph(img, 350, 120, 14, WHITE)        // 上方但在中間：不找（只找左右兩側）
        assertNull(AdX.findSkip(img))
    }

    @Test fun avoidListSkipsTriedSpots() {
        val img = canvas(720, 1600, BLACK)
        skipGlyph(img, 45, 108, 14, WHITE)
        val h = AdX.findSkip(img)!!
        assertNull(AdX.findSkip(img, avoid = listOf(h.x to h.y)))
    }

    @Test fun noiseHasNoSkip() {
        for (seed in 1..25) { val img = canvas(720, 1600, 0); noise(img, seed); assertNull("seed $seed", AdX.findSkip(img)) }
    }

    @Test fun xMarkIsFoundByFindNotFindSkip() {
        val img = canvas(720, 1600, 0xFF1050A0.toInt())
        disc(img, 674, 66, 22, 0xFF303030.toInt())
        for (d in -10..10) for (w in -1..1) {
            img.px[(66 + d) * 720 + 674 + d + w] = WHITE; img.px[(66 + d) * 720 + 674 - d + w] = WHITE
        }
        near(AdX.find(img), 674, 66)
        assertNull(AdX.findSkip(img))
    }

    // ---------- 實機廣告截圖（log 232941）

    private fun shot(name: String): Img {
        val src = ImageIO.read(File("src/test/resources/ads/$name.jpg")) ?: error("cannot read $name")
        val o = BufferedImage(src.width * 2, src.height * 2, BufferedImage.TYPE_INT_RGB)
        val g = o.createGraphics(); g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(src, 0, 0, o.width, o.height, null); g.dispose()
        return Img(o.width, o.height, o.getRGB(0, 0, o.width, o.height, null, 0, o.width))
    }

    @Test fun realAppLovinSkipIcon() {
        // 22:58:16：左上角圓形「▶|」（8 秒出現、16 秒就隱藏；舊版對旁邊的「Google Play」節點 ACTION_CLICK 沒有作用）
        near(AdX.findSkip(shot("applovin_skip_icon")), 52, 108)
        // 23:09:32：同一個圖示疊在影片上，這時無障礙樹裡沒有任何節點
        near(AdX.findSkip(shot("applovin_skip_icon_video")), 52, 108)
    }

    @Test fun realUnityStorePill() {
        // 23:22:49：右上「開啟商店 ▶|」
        near(AdX.findSkip(shot("unity_store_pill")), 665, 84)
    }

    @Test fun realAppLovinLightPill() {
        // 23:26:24：淺色背景上的「▶| Google Play」膠囊（對比只有約 60，最難的一種）
        near(AdX.findSkip(shot("applovin_skip_pill_light")), 46, 102)
    }

    @Test fun realAdsWithoutSkipGlyph() {
        for (n in listOf("230340_605", "225832_987", "232241_316", "232616_516", "230940_870", "225808_135"))
            assertNull("noskip_$n", AdX.findSkip(shot("noskip_$n")))
    }

    @Test fun gameFramesHaveNoSkipOrX() {
        val dir = File("src/test/resources/frames")
        for (f in dir.listFiles()!!.filter { it.name.endsWith(".jpg") }.sorted()) {
            val b = ImageIO.read(f) ?: continue
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width))
            assertNull("skip in ${f.name}", AdX.findSkip(img))
        }
    }

    // ---------- AdRules

    @Test fun collapsedAppLovinLabelTapsTheIconFirst() {
        // 節點「Google Play」[64,97][156,107]（10 px 高）；實機圖示中心 (52,108)、半徑約 22
        val p1 = AdRules.tapPointFor(64, 97, 156, 107, 1, 720)
        assertTrue("first try near the icon: $p1", hypot((p1.first - 52).toDouble(), (p1.second - 108).toDouble()) < 20)
        assertEquals(110 to 102, AdRules.tapPointFor(64, 97, 156, 107, 2, 720))
        assertEquals(p1, AdRules.tapPointFor(64, 97, 156, 107, 3, 720))
    }

    @Test fun normalButtonsAreTappedInTheMiddle() {
        assertEquals(620 to 85, AdRules.tapPointFor(565, 62, 675, 108, 1, 720))   // Unity「開啟商店」
        assertEquals(50 to 82, AdRules.tapPointFor(28, 60, 72, 104, 1, 720))      // Unity「Close」
        assertEquals(615 to 66, AdRules.tapPointFor(529, 38, 702, 94, 1, 720))    // Moloco「Skip」
    }

    @Test fun collapsedLabelOnTheRightTapsItsRightSide() {
        val p = AdRules.tapPointFor(600, 90, 700, 100, 1, 720)
        assertEquals(95, p.second); assertTrue(p.first in 701..716)
    }

    @Test fun homeAndStorePackages() {
        assertTrue(AdRules.isHome("com.android.launcher3"))
        assertTrue(AdRules.isHome("com.bbk.launcher2"))
        assertTrue(AdRules.isHome("com.example.home", homePkg = "com.example.home"))
        assertFalse(AdRules.isHome("com.vitastudio.mahjong"))
        assertFalse(AdRules.isHome(""))
        assertTrue(AdRules.isHomeOrStore("com.android.vending"))
        assertFalse(AdRules.isHomeOrStore("com.facebook.orca"))      // 使用者在用別的 App：不打擾
        assertFalse(AdRules.isHomeOrStore("com.vivo.gallery"))
    }

    @Test fun blankFrames() {
        assertTrue(canvas(720, 1600, BLACK).looksBlank())
        val b = ImageIO.read(File("src/test/resources/frames/141213_001944.jpg"))
        assertFalse(Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).looksBlank())
    }
}
