package tw.mj.bot

/**
 * v2.6：廣告處理裡和 Android 無關的規則（純 Kotlin，可在 JVM 測試）。
 */
object AdRules {
    /** 廣告常跳去的商店、瀏覽器（v2.6 加上 vivo 的應用商店與瀏覽器） */
    val STORES = setOf("com.android.vending", "com.sec.android.app.samsungapps", "com.android.chrome", "com.chrome.beta",
        "com.sec.android.app.sbrowser", "org.mozilla.firefox", "com.microsoft.emmx", "com.opera.browser", "com.brave.browser",
        "com.google.android.googlequicksearchbox", "com.huawei.appmarket", "com.xiaomi.market", "com.bbk.appstore", "com.vivo.browser")

    /** 桌面（Launcher）。vivo V2446 是 com.android.launcher3（畫面 com.bbk.launcher2.Launcher） */
    fun isHome(pkg: String, homePkg: String = ""): Boolean =
        pkg.isNotEmpty() && (pkg == homePkg || pkg.contains("launcher", true) || pkg == "com.miui.home" || pkg == "com.oppo.launcher")

    /** 前景停在這裡太久，bot 可以把遊戲叫回來（桌面、商店、瀏覽器）；別的 App（使用者在用）不算 */
    fun isHomeOrStore(pkg: String, homePkg: String = ""): Boolean = isHome(pkg, homePkg) || pkg in STORES

    /**
     * 第 [attempt] 次（從 1 起算）點同一個有標籤的控制項時要點的位置。
     * 一般按鈕點中心。標籤太扁（高度不到螢幕寬 3%，WebView 收合的文字，例如 AppLovin 的「Google Play」[64,97][156,107]
     * 只有 10 px 高）時，真正的按鈕是旁邊的「▶|」圖示（實機在 (52,108)）：奇數次點標籤外側約 3% 螢幕寬的位置
     * （畫面左半邊的標籤點左側、右半邊點右側），偶數次點標籤中心。
     */
    fun tapPointFor(l: Int, t: Int, r: Int, b: Int, attempt: Int, screenW: Int): Pair<Int, Int> {
        val cx = (l + r) / 2; val cy = (t + b) / 2
        val collapsed = (b - t) < screenW * 0.03f
        if (!collapsed || attempt % 2 == 0) return cx to cy
        val dx = (screenW * 0.03f).toInt()
        val x = if (cx < screenW / 2) (l - dx).coerceAtLeast(4) else (r + dx).coerceAtMost(screenW - 4)
        return x to cy
    }
}

/**
 * v2.6：整張畫面幾乎同一個顏色（全黑、全白）：取 20×20 = 400 個點，亮度最大最小差不到 [tol]。
 * 螢幕擷取被系統遮擋時（vivo「已遮擋隱私應用程式」）會一直是全黑。
 */
fun Img.looksBlank(tol: Int = 12): Boolean {
    var lo = 255; var hi = 0
    for (j in 1..20) for (i in 1..20) {
        val c = px[(h * j / 21) * w + w * i / 21]
        val l = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
        if (l < lo) lo = l
        if (l > hi) hi = l
    }
    return hi - lo < tol
}
