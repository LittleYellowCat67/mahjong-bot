package tw.mj.bot

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * v1.63: closes ads by itself. Rules agreed with the user (11/30):
 *  - only ever tap a close / X / skip control in the top or bottom strip of the screen, never the middle,
 *    never anything labelled install / download / buy / open / price;
 *  - a tap that lands in Google Play (or a browser) is harmless as long as nothing is installed: press system BACK
 *    there and never touch the store page;
 *  - never start an ad by itself — except the yellow "Play On ▶" on Out of Space (the game's own revive offer);
 *  - system BACK on the ad itself only after it has run a while (rewarded ads must finish to give the revive).
 *
 * Ideas taken from GKD (gkd-kit/gkd): read the accessibility node tree (text / content-desc / view id) and
 * click the matching node; anything the tree can't see (WebView / video ads) is found from pixels (AdX).
 *
 * v2.6（MahjongBot，12/05 兩份 log）：
 *  - 一律用「手勢點擊」按廣告的控制項。舊版先用 ACTION_CLICK，回傳 true 就當作按到了；但 AppLovin／Unity／Moloco 的
 *    按鈕都畫在 WebView 裡，ACTION_CLICK 回傳 true 卻什麼都沒發生（22:54 Moloco「Skip」按 5 次無效、手勢點 X 立刻關掉；
 *    23:23 Unity「Close」3 次無效、手勢點 (50,82) 立刻關掉；AppLovin「Google Play」每次都無效 → 卡 90～112 秒）。
 *  - AppLovin 的「▶| Google Play」節點只有 10 px 高（[64,97][156,107]），真正的按鈕是它左邊的「▶|」圖示：
 *    先點圖示、再點文字中心，輪流試；同一個位置隔 2.5 秒可以再試（舊版每個位置只試 2 次，按鈕隱藏後再出現就不理了）。
 *  - 「▶|」沒有節點時從像素找（[AdX.findSkip]），一進廣告就開始找（舊版只找 X，要等 4 秒）。
 *  - 尺寸門檻一律用實際螢幕大小（[setScreen]）；舊版用 displayMetrics（vivo V2446 少了系統列：1457 而不是 1600）。
 *    角落按鈕的像素範圍依寬度換算（JellyBot 是 1080 寬的手機，720 寬時 50 px 的下限會漏掉 44 px 的圖示）。
 *  - 讀節點時跳過系統介面（使用者拉下通知欄時，舊版把通知欄當成廣告來讀）。
 *  - 商店一直退不回遊戲、廣告 100 秒以上都關不掉時，要求 bot 重新開啟遊戲（[RELAUNCH]、[RELAUNCH_HARD]），不再自己停止。
 *
 * v2.8（12/06 log 180549）：
 *  - Meta 廣告「Close Ad」被包在一條寬的可點橫列裡（[108,81][720,135]）→ 舊版當成安裝橫幅不點（17:41:58 起）。
 *    明確標示 Close / Close Ad / 關閉 而且本身是小的可點節點：只要沒有安裝／購買字樣就點（點的位置在它自己裡面，
 *    觸控會先給最裡層的可點節點）。
 *  - Meta 廣告的視窗屬於 com.facebook.katana（或在遊戲套件裡、卻蓋在最上面）：舊版只讀「前景套件」的視窗，
 *    活動事件一說「遊戲在前景」就讀遊戲自己的視窗（沒有文字）→ 當成廣告結束。現在讀最上層的應用程式視窗（任何套件）；
 *    別的 App 的視窗蓋在遊戲上面也算廣告。
 *  - 受保護的廣告視窗截圖全黑（[AdX.blackout]）：bot 看到全黑就交給這裡（[noteBlackout]）；節點讀不到時盲點
 *    Meta 的關閉位置（[AdX.blindClose]），再來返回鍵（8 秒後），45 秒仍全黑就重開遊戲。
 */
class AdCloser(private val svc: AccessibilityService) {
    // ---- foreground activity tracking (fed by TYPE_WINDOW_STATE_CHANGED)
    @Volatile var fgPkg = ""; private set
    @Volatile var fgCls = ""; private set
    @Volatile var prevFgPkg = ""; private set
    @Volatile var fgSince = 0L; private set

    private val prefs get() = svc.getSharedPreferences("cfg", 0)
    @Volatile var gamePkg: String = prefs.getString("gamePkg", "") ?: ""; private set
    @Volatile var gameCls: String = prefs.getString("gameCls", "") ?: ""; private set

    companion object {
        val STORES get() = AdRules.STORES
        /** activities of the usual ad SDKs (AppLovin MAX, AdMob, Unity, ironSource, Vungle/Liftoff, Mintegral, Pangle, Meta, …) */
        val AD_CLASS = Regex("(?i)(applovin|com\\.google\\.android\\.gms\\.ads|unity3d\\.(services|ads)|ironsource|vungle|liftoff|mbridge|mintegral|" +
            "bytedance|pangle|openadsdk|facebook\\.ads|audiencenetwork|inmobi|chartboost|fyber|inneractive|digitalturbine|adcolony|" +
            "moloco|bigo\\.ads|yandex\\.mobile\\.ads|smaato|verve|pubnative|mobilefuse|startapp|tapjoy|\\bads?\\.|AdActivity|InterstitialActivity|RewardedActivity|FullscreenActivity)")
        private val CLOSE_TXT = Regex("(?i)^\\s*([x×✕✖╳]|close( ad| video)?|dismiss|no,? thanks|關閉|关闭|關閉廣告|关闭广告)\\s*$")
        private val CLOSE_ID = Regex("(?i)(close|dismiss|exit_?button|btn_?x\\b|iv_?x\\b)")
        // v1.73: + "Next" (log 141911: AppLovin rewarded playable showed a small top-left "Next" at 33 s for a few
        // seconds; the user saw it as the skip button, the bot didn't know the word)
        private val SKIP_TXT = Regex("(?i)^\\s*(skip( ad| video)?|next|跳過(廣告)?|跳过(广告)?|略過|下一步|下一個)\\s*[>›»]*\\s*$")
        /** v1.65: skip-to-end glyphs (Unity playable: a top-right pill "開啟商店 ▶|" — the user tapped it by hand in
         *  log 115221; it leads to the store, which we leave with BACK) */
        private val SKIP_GLYPH = Regex("(⏭|▶\\s*\\||►\\s*\\||⯈\\s*\\||»|>>|›\\s*\\|)")
        private val SKIP_WORD = Regex("(?i)\\bskip\\b|跳過|跳过")
        private val RESUME_TXT = Regex("(?i)(resume( video)?|continue watching|keep watching|繼續觀看|继续观看|繼續播放)")
        /** v2.21: what must never be tapped even as a last resort (store pages are fine, downloads are not) */
        private val INSTALL = Regex("(?i)(install|download|get it|buy|purchase|subscribe|安裝|安装|下載|下载|購買|购买|立即|注册|註冊|\\$|price)")
        private val STORE_LBL = Regex("(?i)(google ?play|app ?store|play ?store|開啟商店|开启商店|商店)")
        private val BAD = Regex("(?i)(install|download|get it|buy|purchase|\\bopen\\b|learn more|visit|shop|play now|subscribe|安裝|安装|下載|下载|購買|购买|立即|前往|\\$|NT\\$|price|免費下載|google ?play|app ?store|play ?store|商店|应用商店)")
        private const val SYSTEMUI = "com.android.systemui"
        /** v2.8：會把廣告畫在自己的視窗、蓋在遊戲上面的套件（只認這些，避免把手機的遊戲助手之類的浮動視窗當成廣告） */
        private val AD_HOST = Regex("(?i)(facebook|katana|applovin|unity3d|vungle|liftoff|mbridge|mintegral|pangle|bytedance|moloco|ironsource|inmobi|chartboost|\\.ads?\\.|com\\.google\\.android\\.gms)")
        /** v2.6：移出迴圈（舊版每個節點都重新編譯一次，每 0.8 秒最多 300 個節點） */
        private val AD_ID = Regex("close|skip|call.?to.?action|cta|ad_?choice|privacy")
        private val AD_LABEL = Regex("(?i)^(close( ad| button)?|skip( ad)?|關閉|跳過)$")

        /** [step] 的回傳值：請 bot 把遊戲叫回前景（啟動 Intent） */
        const val RELAUNCH = -2L
        /** [step] 的回傳值：請 bot 先結束遊戲的畫面再重開（關掉卡住的廣告畫面） */
        const val RELAUNCH_HARD = -3L

        fun isHome(pkg: String, homePkg: String = "") = AdRules.isHome(pkg, homePkg)
        fun isHomeOrStore(pkg: String, homePkg: String = "") = AdRules.isHomeOrStore(pkg, homePkg)
        fun tapPointFor(l: Int, t: Int, r: Int, b: Int, attempt: Int, screenW: Int) = AdRules.tapPointFor(l, t, r, b, attempt, screenW)
    }

    fun onWindow(pkg: String, cls: String, now: Long) {
        if (pkg == svc.packageName || pkg == SYSTEMUI) return
        // only real activities move the "foreground" (toasts, dialogs and keyboards fire the same event)
        val isAct = try { svc.packageManager.getActivityInfo(ComponentName(pkg, cls), 0); true } catch (_: Throwable) { cls.endsWith("Activity") }
        if (!isAct) return
        if (pkg != fgPkg) prevFgPkg = fgPkg
        if (pkg != fgPkg || cls != fgCls) { fgPkg = pkg; fgCls = cls; fgSince = now; BotLog.add("foreground: $pkg / $cls") }
    }

    /** called on a frame the analyzer recognised as the level: this is the game's own activity */
    fun markGame() {
        if (fgPkg.isEmpty() || STORES.contains(fgPkg) || AD_CLASS.containsMatchIn(fgCls) || isHome(fgPkg)) return
        if (fgPkg != gamePkg || fgCls != gameCls) {
            gamePkg = fgPkg; gameCls = fgCls
            prefs.edit().putString("gamePkg", gamePkg).putString("gameCls", gameCls).apply()
            BotLog.add("game activity learnt: $gamePkg / $gameCls")
        }
    }

    // ---- v2.6：實際螢幕尺寸（截圖、節點座標都是這個）
    @Volatile private var realW = 0
    @Volatile private var realH = 0
    fun setScreen(w: Int, h: Int) { if (w > 0 && h > 0) { realW = w; realH = h } }
    private fun screenW() = if (realW > 0) realW else svc.resources.displayMetrics.widthPixels
    private fun screenH() = if (realH > 0) realH else svc.resources.displayMetrics.heightPixels
    /** 以寬 1080 設計的像素門檻換算到目前的螢幕 */
    private fun px1080(v: Int) = (v * screenW() / 1080f).toInt()

    enum class Ctx { NONE, AD, STORE }
    private var textCheckAt = 0L; private var textOver = false; private var textLogAt = 0L

    /** v2.9：截圖是遊戲自己的哪一種畫面（首頁、關卡、離開對話框、關卡選單；不是就 null）— BotService 設定 */
    @Volatile var gameScreen: ((Img) -> String?)? = null
    private var lastGameShownLog = 0L
    /** v2.9：截圖是遊戲畫面的時間（加 10 秒）與當時的前景活動 → 這段時間、同一個活動，不當成廣告 */
    @Volatile private var gameShownUntil = 0L
    @Volatile private var gameShownCls = ""
    @Volatile private var gameShownPkg = ""
    fun noteGameShown(now: Long) { gameShownUntil = now + 10_000; gameShownCls = fgCls; gameShownPkg = fgPkg }

    /** v2.8：截圖全黑（受保護的廣告視窗）的有效期限；bot 或 [step] 每看到一次全黑就延長 */
    @Volatile private var blackUntil = 0L
    @Volatile var blackSince = 0L; private set
    fun noteBlackout(now: Long) { if (now > blackUntil) blackSince = now; blackUntil = now + 2500 }
    fun blackoutActive(now: Long) = now < blackUntil

    fun context(now: Long): Ctx {
        if (now < blackUntil && fgPkg !in STORES && !isHome(fgPkg)) return Ctx.AD
        // v2.9：截圖剛確認是遊戲自己的畫面、前景活動也沒換 → 不是廣告（換了新的活動就照常判斷）
        if (now < gameShownUntil && fgCls == gameShownCls && fgPkg == gameShownPkg) return Ctx.NONE
        if (fgPkg in STORES && (prevFgPkg == gamePkg || now - lastAdSeen < 180_000)) return Ctx.STORE
        if (AD_CLASS.containsMatchIn(fgCls) && fgCls != gameCls) return Ctx.AD
        // another activity inside the game's package that isn't the game itself (an ad SDK we don't know by name)
        if (gamePkg.isNotEmpty() && fgPkg == gamePkg && gameCls.isNotEmpty() && fgCls != gameCls) return Ctx.AD
        // v1.93 (log 173854): a Meta ad (OKX) stayed on screen while the activity events already said "game" (the ad
        // activity flipped back to GGISplash within 0.4 s each time). The game's own Unity window has no text nodes at
        // all; visible text in the game's window = an ad drawn over it. Checked at most every 0.8 s.
        if (fgPkg == gamePkg && fgPkg.isNotEmpty()) {
            if (now - textCheckAt > 800) { textCheckAt = now; textOver = (adSurfaceShowing() == true) || foreignOnTop() }
            if (textOver) { if (now - textLogAt > 5000) { textLogAt = now; BotLog.add("AD: text on top of the game's window -> treating it as an ad") }; return Ctx.AD }
        }
        return Ctx.NONE
    }

    // ---- one ad "episode" (from the first ad frame until the game is back)
    var episodeStart = 0L; private set
    var lastAdSeen = 0L; private set
    var rewarded = false
    private var lastAction = 0L
    private var lastWasTap = false
    private var lastBack = 0L
    private var backs = 0
    private var storeBacks = 0
    private var lastStoreBack = 0L
    private var relaunches = 0
    /** v2.6：重新開啟遊戲後的緩衝期（遊戲的啟動畫面也是「遊戲套件裡的別的畫面」，這段時間不按返回、不再要求重開） */
    private var graceUntil = 0L
    fun grace(until: Long) { graceUntil = until }
    private val badSpots = ArrayList<Pair<Int, Int>>()
    /** v1.73: spots whose tap opened the store (kept 10 min, across episodes): never tap them again */
    private val storeSpots = ArrayList<Triple<Int, Int, Long>>()
    private var lastTapX = -1; private var lastTapY = -1; private var lastTapAt = 0L; private var lastTapAge = 0L
    private var lastTapStoreSkip = false
    private var lastTapKey = ""
    private fun noteTap(x: Int, y: Int, now: Long, storeSkip: Boolean, k: String) {
        lastTapStoreSkip = storeSkip; lastTapX = x; lastTapY = y; lastTapAt = now; lastTapAge = now - episodeStart
        lastTapKey = k; lastWasTap = true; actions++
    }

    /**
     * v2.6：每個位置的嘗試次數、上次時間、開過幾次商店。舊版只有次數：按鈕隱藏後再出現，用完次數就再也不點。
     * 現在是「20 秒內最多 N 次、每次隔 2.5 秒」：停了 20 秒沒試，次數歸零（跳過鈕常常要倒數完才有效）；
     * 同一個位置點了兩次都跳到商店 → 這段廣告不再點它（那是商店連結，不是跳過）。
     */
    private class Spot(var tries: Int = 0, var last: Long = 0L, var storeOpens: Int = 0)
    private val spots = HashMap<String, Spot>()
    private fun key(kind: Char, x: Int, y: Int) = "$kind${x / 30},${y / 30}"
    private fun ready(k: String, now: Long, max: Int, gap: Long = 2500): Boolean {
        val s = spots[k] ?: return true
        if (s.storeOpens >= 2) return false
        if (s.tries < 99 && now - s.last > 20_000) s.tries = 0
        return s.tries < max && now - s.last >= gap
    }
    private fun bump(k: String, now: Long): Int { val s = spots.getOrPut(k) { Spot() }; s.tries++; s.last = now; return s.tries }
    /** 這個位置在 20 秒內已試滿 [max] 次（或被禁止） */
    private fun exhausted(k: String, now: Long, max: Int): Boolean {
        val s = spots[k] ?: return false
        return s.tries >= 99 || s.storeOpens >= 2 || (now - s.last <= 20_000 && s.tries >= max)
    }
    private fun ban(k: String, now: Long) { spots[k] = Spot(99, now) }

    /** v2.8：這一步的截圖是全黑；盲點的次數（每段廣告） */
    private var blackNow = false
    private var blindTaps = 0
    private var dumps = 0
    private var lastTreeSig = 0
    private var frames = 0
    var actions = 0; private set

    fun inEpisode() = episodeStart != 0L

    fun endEpisode(why: String) {
        if (episodeStart == 0L) return
        BotLog.add("AD episode over after ${(System.currentTimeMillis() - episodeStart) / 1000}s ($why), $actions actions")
        episodeStart = 0; rewarded = false; badSpots.clear(); spots.clear(); dumps = 0; lastTreeSig = 0; frames = 0; actions = 0
        storeBacks = 0; backs = 0; relaunches = 0; lastWasTap = false; blindTaps = 0
    }

    /**
     * One step inside an ad / store. Returns the delay until the next step, or [RELAUNCH] / [RELAUNCH_HARD]
     * when the bot should bring the game back (status text already set from [lastNote]).
     */
    var lastNote = ""; private set

    /** 存廣告截圖的時間點（秒）：前面密、後面疏，長時間卡住時也看得到後來的畫面 */
    private val FRAME_AT = longArrayOf(0, 3, 8, 15, 30, 60, 100, 150, 240)

    fun step(ctx: Ctx, img: Img?, now: Long, tap: (Int, Int) -> Boolean): Long {
        lastAdSeen = now
        if (img != null) setScreen(img.w, img.h)
        if (episodeStart == 0L) {
            episodeStart = now; lastAction = 0; lastBack = 0; lastWasTap = false
            BotLog.add("=== AD episode start (${if (rewarded) "rewarded – Play On" else "interstitial"}): $fgPkg / $fgCls")
        }
        val age = now - episodeStart
        if (ctx == Ctx.STORE) return storeStep(now)
        // v2.8：截圖全黑 → 受保護的廣告視窗還在（活動事件可能已經說「遊戲在前景」）
        blackNow = img != null && AdX.blackout(img)
        // v2.10：全黑但最上層只有遊戲自己的畫面 → 不是廣告（不盲點、不按返回鍵），交回主迴圈處理（重開遊戲）
        if (blackNow && gameWindowOnly() != null) {
            blackNow = false; blackUntil = 0L
            if (now - lastGameShownLog > 5000) { lastGameShownLog = now; BotLog.add("AD: screen is black but the top window is only the game's own view -> not an ad") }
            noteGameShown(now)
            return 600
        }
        if (blackNow) noteBlackout(now)
        storeBacks = 0
        // v2.6：會自動隱藏的跳過鈕要第一時間點：沒有動作時每 0.6 秒看一次（舊版 1.2 秒），點過之後等 1.3 秒看結果
        if (now - lastAction < (if (lastWasTap) 1300L else 600L)) return 200
        lastAction = now; lastWasTap = false
        val sb = StringBuilder()
        // 使用者拉下通知欄／快速設定：不要動（舊版會把通知欄當成廣告的節點來讀）
        if (systemUiOnTop()) {
            lastNote = "通知欄開著：等它收起"
            return 800
        }
        if (Build.VERSION.SDK_INT >= 33) try { svc.clearCache() } catch (_: Throwable) {}    // WebView 的節點變化很快：每次重新讀
        val root = rootOfApp()
        // v1.65: dump the tree whenever its labels change (log 115221: the skip pill appeared after 15 s, long after
        // the last dump at 2 s)
        if (root != null && dumps < 12) {
            val d = dump(root); val sig = d.lines().joinToString("|") { it.substringAfter(']').trim() }.hashCode()
            if (sig != lastTreeSig) { lastTreeSig = sig; dumps++; sb.append("AD tree (${(age / 1000)}s):\n").append(d) }
        }
        val acted = act(root, img, age, now, tap, sb)
        if (img != null && frames < FRAME_AT.size && age >= FRAME_AT[frames] * 1000) {
            frames++; BotLog.saveFrame(svc, img, "ad", sb.toString())
        } else if (sb.isNotEmpty()) BotLog.add(sb.toString())
        if (acted != null) return acted
        if (age > 150_000) { lastNote = "廣告 ${age / 1000}s 還關不掉（關掉後自動繼續）"; return 1500 }
        lastNote = "廣告 ${age / 1000}s：等關閉鈕出現…"
        return 600
    }

    /** 回傳下一步的延遲（有動作）或 null（這一步沒有動作） */
    private fun act(root: AccessibilityNodeInfo?, img: Img?, age: Long, now: Long, tap: (Int, Int) -> Boolean, sb: StringBuilder): Long? {
        storeSpots.removeAll { now - it.third > 600_000 }
        // 1) rewarded: a "close the video? you'll lose the reward" dialog -> keep watching
        if (rewarded && root != null) find(root) { lbl, _ -> RESUME_TXT.containsMatchIn(lbl) && !BAD.containsMatchIn(lbl) }?.let { (n, lbl) ->
            if (click(n, tap, sb, "resume '$lbl'", root, now, 'n', 3)) { lastNote = "廣告：繼續觀看（保住復活）"; return 1300 }
        }
        val skipOk = !rewarded || age > 30_000
        // 2) a labelled close / skip control in the top or bottom strip
        if (root != null) {
            val hit = find(root) { lbl, r ->
                val parts = lbl.split('|'); val words = parts.filter { !it.startsWith("id=") }; val ids = parts.filter { it.startsWith("id=") }
                // v1.79: skip spots already used up (else the topmost refused node hides a second, real close button)
                ready(key('n', r.centerX(), r.centerY()), now, 4) &&
                edge(r) && small(r) && words.none { BAD.containsMatchIn(it) } &&
                    (words.any { CLOSE_TXT.matches(it) } || ids.any { CLOSE_ID.containsMatchIn(it) } ||
                        (skipOk && words.any { SKIP_TXT.matches(it) || SKIP_GLYPH.containsMatchIn(it) }))
            }
            if (hit != null && click(hit.first, tap, sb, "node '${hit.second}'", root, now, 'n', 4)) { lastNote = "廣告：按關閉（${hit.second.take(20)}）"; return 1300 }
        }
        // 2c) v2.8：畫面全黑、節點也沒找到關閉鈕 → 盲點 Meta 的「Close Ad」位置（每 20 秒最多 2 次，間隔 4 秒）
        if (blackNow && now - blackSince > 1500) {
            val (bx, by) = AdX.blindClose(screenW(), screenH())
            val k = key('b', bx, by)
            if (ready(k, now, 2, 4000) && blindTaps < 6) {
                val n = bump(k, now); blindTaps++
                val ok = tap(bx, by)
                noteTap(bx, by, now, storeSkip = false, k = k)
                sb.append("AD: screen is black (protected ad window, ${(now - blackSince) / 1000}s) and no close node -> blind tap at Meta's Close Ad spot ($bx,$by) try $n${if (!ok) " (gesture not delivered)" else ""}\n")
                lastNote = "廣告畫面全黑：點右上角關閉位置"
                return 1300
            }
        }
        // 2a) v2.22 (user 16:01: the button hides again if it is not tapped at once; it does not always open the store,
        // and even then nothing gets installed -> tap it right away). Unity "Skip 開啟商店", AppLovin "▶| Google Play".
        // v2.6：手勢點擊；扁平的文字節點先點旁邊的「▶|」圖示；像素也找得到圖示時直接點圖示。
        if (root != null && skipOk) {
            val hit = find(root) { lbl, r ->
                val words = lbl.split('|').filter { !it.startsWith("id=") }
                // 單純「Skip」字樣由第 2 步處理；第 2 步試滿了，這裡才接手（舊版的「最後手段」）。避免同一顆鈕被兩條路輪流點
                val plainSkip = words.any { SKIP_TXT.matches(it) || CLOSE_TXT.matches(it) } && words.none { STORE_LBL.containsMatchIn(it) || SKIP_GLYPH.containsMatchIn(it) }
                ready(key('s', r.centerX(), r.centerY()), now, 6) &&
                    (!plainSkip || exhausted(key('n', r.centerX(), r.centerY()), now, 4)) &&
                    r.centerY() < screenH() * 0.18f && small(r) && words.none { INSTALL.containsMatchIn(it) } &&
                    words.any { SKIP_GLYPH.containsMatchIn(it) || SKIP_WORD.containsMatchIn(it) || STORE_LBL.containsMatchIn(it) }
            }
            if (hit != null) {
                val r = Rect(); hit.first.getBoundsInScreen(r)
                val k = key('s', r.centerX(), r.centerY()); val n = bump(k, now)
                // 像素找到的「▶|」在這個標籤旁邊（同一列、120 px 內）→ 點圖示本身
                val glyph = img?.let { AdX.findSkip(it, avoid = storeSpotsXY()) }
                    ?.takeIf { Math.abs(it.y - r.centerY()) < px1080(60) && it.x > r.left - px1080(180) && it.x < r.right + px1080(180) }
                val (x, y) = glyph?.let { it.x to it.y } ?: tapPointFor(r.left, r.top, r.right, r.bottom, n, screenW())
                val cta = ctaAt(root, x, y, listOf(hit.first))
                if (cta != null) {
                    ban(k, now)
                    sb.append("AD: skip-to-store control '${hit.second}' $r: tap point ($x,$y) lies inside $cta -> not tapping\n")
                    return null
                }
                val ok = gesture(tap, x, y, hit.first, n)
                noteTap(x, y, now, storeSkip = true, k = k)
                sb.append("AD: skip-to-store control '${hit.second}' $r -> tap ($x,$y)${if (glyph != null) " on the ▶| icon" else ""} try $n${if (!ok) " (gesture not delivered)" else ""} (store opens -> BACK only)\n")
                lastNote = "廣告：按跳過（跳到商店會按返回）"
                return 1300
            }
        }
        // 3) v2.6：像素：角落的 X（3 秒後）優先，其次是上方的「▶|」（一進廣告就找）
        if (img != null) {
            val avoid = badSpots + storeSpotsXY()
            val h = if (age > (if (rewarded) 12_000 else 3_000)) AdX.find(img, avoid = avoid, log = sb) else null
            // v1.73: an "X" inside a wide clickable element (install banner / CTA strip) or a node with an install /
            // buy label is not a close button
            val cta = if (h != null && root != null) ctaAt(root, h.x, h.y) else null
            if (h != null && cta != null) {
                badSpots += h.x to h.y
                sb.append("AD: corner X at (${h.x},${h.y}) lies inside $cta -> not a close button, ignored\n")
            } else if (h != null && ready(key('x', h.x, h.y), now, 3)) {
                val n = bump(key('x', h.x, h.y), now)
                if (n >= 3) badSpots += h.x to h.y          // third try: after this one, give the spot up
                sb.append("AD: tap corner X at (${h.x},${h.y}) try $n\n")
                tap(h.x, h.y); noteTap(h.x, h.y, now, storeSkip = false, k = key('x', h.x, h.y))
                lastNote = "廣告：點角落 X"
                return 1300
            }
            if (skipOk && age > 800) {
                val g = AdX.findSkip(img, avoid = avoid, log = sb)
                val gk = g?.let { key('g', it.x, it.y) } ?: ""
                if (g != null && ready(gk, now, 6) && (root == null || ctaAt(root, g.x, g.y) == null)) {
                    val n = bump(gk, now)
                    sb.append("AD: tap ▶| skip icon at (${g.x},${g.y}) try $n (found from pixels)\n")
                    tap(g.x, g.y); noteTap(g.x, g.y, now, storeSkip = true, k = gk)
                    lastNote = "廣告：點「▶|」跳過"
                    return 1300
                }
            }
        }
        // 2b) v1.88 (log 160828, AppLovin interstitial, 110 s): the skip control was an UNLABELLED small clickable View
        // in the top-left corner ([28,104][145,223], a "▶|" icon). A small, roughly square, clickable node in a top corner
        // is a skip / close button candidate.
        if (root != null && age > (if (rewarded) 30_000 else 6_000)) {
            val c = cornerButton(root, now)
            if (c != null) {
                val (node, r) = c
                val k = key('c', r.centerX(), r.centerY())
                val n = bump(k, now)
                val ok = gesture(tap, r.centerX(), r.centerY(), node, n)
                sb.append("AD: unlabelled corner button $r -> tap try $n${if (!ok) " (gesture not delivered)" else ""}\n")
                noteTap(r.centerX(), r.centerY(), now, storeSkip = false, k = k)
                lastNote = "廣告：點角落按鈕"
                return 1300
            }
        }
        // 4) system BACK once the ad has run long enough (many ads accept it after their countdown)
        val backAfter = if (blackNow) 8_000L else if (rewarded) 35_000L else 20_000L
        // v2.9（使用者 12/07：卡在「Quit / Are you sure you want to quit?」）：截圖其實是遊戲自己的畫面（首頁、關卡、
        // 離開對話框、關卡選單）→ 廣告已經不在了；在首頁按返回鍵只會跳出離開遊戲對話框。不按，交回主迴圈處理。
        val gameShown = if (age > 4000 && img != null && !blackNow) gameScreen?.invoke(img) else null
        if (gameShown != null) {
            if (now - lastGameShownLog > 5000) { lastGameShownLog = now; sb.append("AD: screenshot shows the game ($gameShown) -> the ad is gone, not pressing BACK\n") }
            noteGameShown(now)
            return 600
        }
        if (age > backAfter && now - lastBack > 8000 && now >= graceUntil) {
            lastBack = now; backs++; actions++
            sb.append("AD: no close control found${if (blackNow) " (screen black)" else ""} -> BACK #$backs\n")
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            lastNote = "廣告：按返回鍵"
            return 1300
        }
        // 5) v2.6：100 秒以上、返回鍵也試過 3 次都沒用 → 重新開啟遊戲（關掉卡住的廣告畫面）。每段廣告最多 2 次。
        val blackLong = blackNow && now - blackSince > 45_000L * (relaunches + 1) && backs >= 2
        if ((blackLong || (age > 100_000L * (relaunches + 1) && backs >= 3)) && relaunches < 2 && now >= graceUntil) {
            relaunches++
            sb.append("AD: ${age / 1000}s and nothing closes it -> restart the game's screens (#$relaunches)\n")
            lastNote = "廣告關不掉：重新開啟遊戲"
            return RELAUNCH_HARD
        }
        return null
    }

    /** 商店／瀏覽器在前景：只按返回。v2.6：返回 4 次還在 → 請 bot 把遊戲叫回前景（舊版 8 次後直接停止 bot） */
    private fun storeStep(now: Long): Long {
        if (now - lastStoreBack < 1500) return 400
        // v1.73/v1.75: our own tap opened the store. User 11/30: real skip buttons can open a page too, so a spot is
        // only remembered when the tap came in the first 15 s of the ad (before any real skip/close shows up);
        // later ones are not remembered (the install-banner check, ctaAt, still guards the corner X)
        if (lastTapAt > 0 && now - lastTapAt < 3500) {
            if (lastTapStoreSkip) {
                val n = spots[lastTapKey]?.let { it.storeOpens++; it.storeOpens } ?: 0
                BotLog.add("AD: the skip-to-store control opened the store (expected, $n time(s) from this spot) -> BACK" +
                    if (n >= 2) "; not tapping that spot again in this ad" else ", still allowed next time")
            }
            else if (lastTapAge < 15_000) {
                storeSpots += Triple(lastTapX, lastTapY, now)
                BotLog.add("AD: the tap at ($lastTapX,$lastTapY) ${lastTapAge / 1000}s into the ad opened the store -> never tapping there again")
            } else BotLog.add("AD: the tap at ($lastTapX,$lastTapY) ${lastTapAge / 1000}s into the ad opened the store (late: may be a real skip that opens a page) -> not remembered")
            lastTapAt = 0
        }
        storeBacks++; lastStoreBack = now
        if (storeBacks > 4 && relaunches < 3 && now >= graceUntil) {
            relaunches++; storeBacks = 0
            BotLog.add("AD: BACK does not leave $fgPkg -> bring the game back (#$relaunches)")
            lastNote = "商店退不回遊戲：重新開啟遊戲"
            return RELAUNCH
        }
        BotLog.add("AD: store/browser in front ($fgPkg) -> BACK #$storeBacks (nothing tapped there)")
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        lastNote = "廣告跳到商店 → 返回"
        return 1500
    }

    private fun storeSpotsXY() = storeSpots.map { it.first to it.second }

    /**
     * v2.6：手勢點擊（真的觸控，WebView 裡的按鈕才會反應）；第 3 次起再補一次 ACTION_CLICK（少數原生按鈕被透明層蓋住時）。
     * 回傳手勢是否送達。
     */
    private fun gesture(tap: (Int, Int) -> Boolean, x: Int, y: Int, node: AccessibilityNodeInfo?, attempt: Int): Boolean {
        val ok = tap(x, y)
        if (attempt >= 3 && node != null) try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) {}
        return ok
    }

    /**
     * v1.72: is an ad surface on screen right now? (null = can't tell). Log 135414: a Vungle interstitial played a
     * Jelly Busters gameplay video, the picture looked like the game, the bot trusted the picture and tapped 3 times
     * inside the ad (each opened the Play Store). An ad window has a big WebView/VideoView or a close/skip/CTA node.
     */
    /**
     * v2.10（12/07 log 085107）：畫面全黑時，最上層的應用程式視窗是不是「只有遊戲自己的畫面」：
     * 屬於遊戲套件、前景活動不是廣告活動、整棵樹沒有任何文字或可點的小元件（Unity 遊戲只有一個 SurfaceView「Game view」）。
     * 是 → 回傳說明（全黑是遊戲自己的視窗截不到，不是廣告）；不是或讀不到 → null。
     */
    fun gameWindowOnly(): String? = try {
        val own = svc.packageName
        var top: AccessibilityNodeInfo? = null
        for (w in svc.windows.sortedByDescending { it.layer }) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            val p = r.packageName?.toString() ?: continue
            if (p == own || p == SYSTEMUI) continue
            top = r; break
        }
        val root = top
        val pkg = root?.packageName?.toString() ?: ""
        val isGamePkg = pkg.isNotEmpty() && (pkg == gamePkg || (gamePkg.isEmpty() && pkg == fgPkg && pkg.contains("mahjong", ignoreCase = true)))
        if (root == null || !isGamePkg || AD_CLASS.containsMatchIn(fgCls) || (gameCls.isNotEmpty() && fgPkg == gamePkg && fgCls != gameCls && gameCls.isNotEmpty())) null
        else {
            val area = screenW().toLong() * screenH()
            var count = 0; var surface = false; var other = false
            val q = ArrayDeque<AccessibilityNodeInfo>(); q += root
            while (q.isNotEmpty() && count < 200 && !other) {
                val n = q.removeFirst(); count++
                val cls = n.className?.toString() ?: ""
                if (cls.contains("SurfaceView")) surface = true
                val txt = n.text?.toString()?.trim() ?: ""
                val cd = n.contentDescription?.toString()?.trim() ?: ""
                if (txt.isNotEmpty() || (cd.isNotEmpty() && !cd.equals("Game view", ignoreCase = true))) other = true
                val r = Rect(); n.getBoundsInScreen(r)
                if (n.isClickable && r.width().toLong() * r.height() < area / 2) other = true
                for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
            }
            if (!other && surface && count <= 30) "${fgCls.substringAfterLast('.')}，只有遊戲畫面 $count 個節點" else null
        }
    } catch (_: Throwable) { null }

    fun adSurfaceShowing(): Boolean? {
        val root = rootOfApp() ?: return null
        val area = screenW().toLong() * screenH()
        var found = false; var count = 0
        val q = ArrayDeque<AccessibilityNodeInfo>(); q += root
        while (q.isNotEmpty() && count < 300 && !found) {
            val n = q.removeFirst(); count++
            val cls = n.className?.toString() ?: ""
            val id = n.viewIdResourceName?.lowercase() ?: ""
            val r = Rect(); n.getBoundsInScreen(r)
            val big = r.width().toLong() * r.height() > area * 6 / 10
            if (big && (cls.contains("WebView") || cls.contains("VideoView") || cls.contains("TextureView") && id.isNotEmpty())) found = true
            if (AD_ID.containsMatchIn(id)) found = true
            if (AD_LABEL.containsMatchIn(label(n).substringBefore("|id="))) found = true
            // v1.91 (log 172407): a Meta (AudienceNetworkActivity) ShopBack ad has no WebView/VideoView/close id, the picture
            // was read as the game and the bot tapped into it (Play Store opened). The game's own window (Unity) carries
            // no text at all: any visible text inside an ad SDK's window means the ad is still there.
            if (n.isVisibleToUser && (n.text?.toString()?.trim()?.length ?: 0) >= 3) found = true
            for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
        }
        return found
    }

    /** v1.88: a small unlabelled clickable node in a top corner (skip / close icon without text) */
    private fun cornerButton(root: AccessibilityNodeInfo, now: Long): Pair<AccessibilityNodeInfo, Rect>? {
        val sw = screenW(); val sh = screenH()
        // v2.6：像素範圍依寬度換算（原本 50..230 是 1080 寬的手機量的）
        val lo = px1080(50); val hi = px1080(230)
        val q = ArrayDeque<AccessibilityNodeInfo>(); q += root; var seen = 0
        var best: Pair<AccessibilityNodeInfo, Rect>? = null
        while (q.isNotEmpty() && seen < 2000) {
            val n = q.removeFirst(); seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
            if (!n.isClickable || !n.isVisibleToUser) continue
            val r = Rect(); n.getBoundsInScreen(r)
            val w = r.width(); val h = r.height()
            if (w !in lo..hi || h !in lo..hi || w > h * 2 || h > w * 2) continue
            if (r.centerY() > sh * 0.15f) continue
            if (r.centerX() > sw * 0.22f && r.centerX() < sw * 0.78f) continue
            val l = label(n)
            if (BAD.containsMatchIn(l)) continue
            if (l.split('|').any { !it.startsWith("id=") && it.length > 3 }) continue        // has real words: step 2 judges those
            if (!ready(key('c', r.centerX(), r.centerY()), now, 3, 3000)) continue
            if (storeSpots.any { Math.abs(it.first - r.centerX()) < 60 && Math.abs(it.second - r.centerY()) < 60 }) continue
            if (ctaAt(root, r.centerX(), r.centerY()) != null) continue
            if (best == null || r.centerY() < best.second.centerY()) best = n to r
        }
        return best
    }

    /**
     * v1.73: the wide clickable element (banner, CTA strip) or install/buy-labelled node containing (x, y), if any.
     * v2.6：[except] = 要點的控制項本身（和它可點的父節點）不算（寬一點的「Skip」按鈕不會被當成橫幅）。
     */
    private fun ctaAt(root: AccessibilityNodeInfo, x: Int, y: Int, except: List<AccessibilityNodeInfo> = emptyList(), labelsOnly: Boolean = false): String? {
        val q = ArrayDeque<AccessibilityNodeInfo>(); q += root; var seen = 0
        val r = Rect(); val sw = screenW(); val area = sw.toLong() * screenH()
        while (q.isNotEmpty() && seen < 1500) {
            val n = q.removeFirst(); seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
            n.getBoundsInScreen(r)
            if (!r.contains(x, y)) continue
            if (except.any { it == n }) continue
            val l = label(n)
            if (BAD.containsMatchIn(l)) return "'$l' $r"
            val full = r.width().toLong() * r.height() > area / 2
            if (!labelsOnly && n.isClickable && !full && r.width() > sw / 4) return "a wide clickable ${n.className?.toString()?.substringAfterLast('.')} $r"
        }
        return null
    }

    // ---- node tree helpers

    /**
     * v2.6：前景 App 的視窗。先找「前景套件」的應用程式視窗，再退回 rootInActiveWindow；
     * 永遠不回傳系統介面（通知欄）或自己的懸浮按鈕。舊版在使用者拉下通知欄時回傳 SystemUI 的整棵樹（12/05 23:23:06）。
     */
    private fun rootOfApp(): AccessibilityNodeInfo? {
        val own = svc.packageName
        try {
            // 上層的視窗先（廣告畫面蓋在遊戲畫面上時，兩個都是遊戲套件的應用程式視窗）。
            // v2.8：前景套件或廣告套件（[AD_HOST]）— Meta 廣告的視窗屬於 com.facebook.katana，活動事件卻說遊戲在前景（12/06 18:01）
            for (w in svc.windows.sortedByDescending { it.layer }) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = w.root ?: continue
                val p = r.packageName?.toString() ?: continue
                if (p == own || p == SYSTEMUI) continue
                if (p == fgPkg || AD_HOST.containsMatchIn(p)) return r
            }
        } catch (_: Throwable) {}
        val r = try { svc.rootInActiveWindow } catch (_: Throwable) { null } ?: return null
        val p = r.packageName?.toString()
        return if (p == own || p == SYSTEMUI) null else r
    }

    /**
     * v2.8：最上層的應用程式視窗屬於廣告套件（[AD_HOST]，例如 Meta 的 com.facebook.katana），而且蓋住大半個畫面
     * → 廣告蓋在遊戲上面。使用者自己切到別的 App 時，活動事件會說前景是那個 App，不會走到這裡；不認得的套件不算
     * （受保護的廣告另外由「截圖全黑」處理）。
     */
    private var foreignLogAt = 0L
    private fun foreignOnTop(): Boolean = try {
        val own = svc.packageName
        var res = false
        for (w in svc.windows.sortedByDescending { it.layer }) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            val p = r.packageName?.toString() ?: continue
            if (p == own || p == SYSTEMUI) continue
            if (p != gamePkg && !isHomeOrStore(p) && AD_HOST.containsMatchIn(p)) {
                val b = Rect(); w.getBoundsInScreen(b)
                if (b.width().toLong() * b.height() > screenW().toLong() * screenH() / 2) {
                    val t = System.currentTimeMillis()
                    if (t - foreignLogAt > 5000) { foreignLogAt = t; BotLog.add("AD: window of $p is on top of the game -> treating it as an ad") }
                    res = true
                }
            }
            break
        }
        res
    } catch (_: Throwable) { false }

    /** 通知欄／快速設定拉下來了（系統介面是目前互動中的視窗，而且蓋住大半個畫面） */
    private fun systemUiOnTop(): Boolean = try {
        val r = svc.rootInActiveWindow
        if (r == null || r.packageName?.toString() != SYSTEMUI) false
        else { val b = Rect(); r.getBoundsInScreen(b); b.height() > screenH() / 2 }
    } catch (_: Throwable) { false }

    /** top 18 % or bottom 13 % of the screen (user: corners / edges only) */
    private fun edge(r: Rect): Boolean { val h = screenH(); return r.centerY() < h * 0.18f || r.centerY() > h * 0.87f }
    private fun small(r: Rect) = r.width() in 1..(screenW() * 45 / 100) && r.height() in 1..(screenH() / 8)

    private fun label(n: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>()
        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { parts += it.trim() }
        n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { parts += it.trim() }
        n.viewIdResourceName?.let { parts += "id=" + it.substringAfter(":id/") }
        return parts.joinToString("|")
    }

    private fun find(root: AccessibilityNodeInfo, pred: (String, Rect) -> Boolean): Pair<AccessibilityNodeInfo, String>? {
        val q = ArrayDeque<AccessibilityNodeInfo>(); q.add(root); var seen = 0
        val r = Rect()
        var best: Pair<AccessibilityNodeInfo, String>? = null; var bestY = Int.MAX_VALUE
        while (q.isNotEmpty() && seen < 3000) {
            val n = q.removeFirst(); seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            if (!n.isVisibleToUser) continue
            val l = label(n); if (l.isEmpty()) continue
            n.getBoundsInScreen(r)
            if (r.isEmpty || r.right <= 0 || r.bottom <= 0 || r.left >= screenW() || r.top >= screenH()) continue    // 畫面外
            if (pred(l, r)) { val y = r.centerY(); if (y < bestY) { bestY = y; best = n to l } }   // the topmost one
        }
        return best
    }

    /**
     * 點一個有標籤的控制項。v2.6：一律手勢點擊（位置見 [tapPointFor]）；同一位置最多 [max] 次、間隔 2.5 秒。
     * 可點的父節點若是安裝／商店按鈕，或點擊位置落在安裝橫幅裡，就不點。
     */
    private fun click(n: AccessibilityNodeInfo, tap: (Int, Int) -> Boolean, sb: StringBuilder, what: String, root: AccessibilityNodeInfo?,
                      now: Long, kind: Char, max: Int): Boolean {
        val r = Rect(); n.getBoundsInScreen(r)
        val k = key(kind, r.centerX(), r.centerY())
        if (!ready(k, now, max)) return false
        // the node itself or a clickable parent that is still a small control
        var c: AccessibilityNodeInfo? = n; var depth = 0
        while (c != null && !c.isClickable && depth < 3) { c = c.parent; depth++ }
        val cr = Rect(); c?.getBoundsInScreen(cr)
        // v1.79: the clickable parent is what really gets clicked: its own label must not be install / buy / store
        if (c != null && c !== n && BAD.containsMatchIn(label(c))) {
            ban(k, now); sb.append("AD: $what sits in '${label(c)}' -> not clicking\n"); return false
        }
        val t = (spots[k]?.tries ?: 0) + 1
        val (x, y) = tapPointFor(r.left, r.top, r.right, r.bottom, t, screenW())
        // v1.79: a tap inside an install banner / CTA strip (or a big clickable parent) is the ad itself -> never tap there
        // v2.8：明確寫著 Close / 關閉、本身是小的可點節點 → 只檢查安裝／購買字樣，不管外面包著的寬橫列
        // （Meta「Close Ad」[612,81][720,135] 在可點的 [108,81][720,135] 裡；觸控先給最裡層的可點節點）
        val trusted = n.isClickable && small(r) && label(n).split('|').filter { !it.startsWith("id=") }.any { CLOSE_TXT.matches(it) }
        val cta = if (root != null) ctaAt(root, x, y, listOfNotNull(n, c), labelsOnly = trusted) else null
        if (cta != null || (!trusted && c != null && c.isClickable && !small(cr))) {
            ban(k, now)
            sb.append("AD: $what at $r lies inside ${cta ?: "a big clickable area $cr"} -> not tapping\n")
            return false
        }
        bump(k, now)
        val ok = gesture(tap, x, y, c ?: n, t)
        sb.append("AD: click $what at $r -> tap ($x,$y) try $t${if (!ok) " (gesture not delivered)" else ""}\n")
        noteTap(x, y, now, storeSkip = false, k = k)
        return true
    }

    private fun dump(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder(); val r = Rect()
        fun rec(n: AccessibilityNodeInfo, d: Int) {
            if (sb.length > 6000 || d > 40) return
            n.getBoundsInScreen(r)
            val l = label(n)
            if (l.isNotEmpty() || n.isClickable) sb.append("  ".repeat(minOf(d, 12))).append(n.className?.toString()?.substringAfterLast('.')).append(' ')
                .append(r.toShortString()).append(if (n.isClickable) " CLICK" else "").append(if (!n.isVisibleToUser) " hidden" else "").append(' ').append(l).append('\n')
            for (i in 0 until n.childCount) n.getChild(i)?.let { rec(it, d + 1) }
        }
        rec(root, 0)
        return sb.toString().ifEmpty { "  (empty tree)\n" }
    }
}
