package com.mujie.jellybot

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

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
 */
class AdCloser(private val svc: AccessibilityService) {
    // ---- foreground activity tracking (fed by TYPE_WINDOW_STATE_CHANGED)
    @Volatile var fgPkg = ""; private set
    @Volatile var fgCls = ""; private set
    @Volatile var prevFgPkg = ""; private set
    @Volatile var fgSince = 0L; private set

    private val prefs get() = svc.getSharedPreferences("cfg", 0)
    var gamePkg: String = prefs.getString("gamePkg", "") ?: ""; private set
    var gameCls: String = prefs.getString("gameCls", "") ?: ""; private set

    companion object {
        val STORES = setOf("com.android.vending", "com.sec.android.app.samsungapps", "com.android.chrome", "com.chrome.beta",
            "com.sec.android.app.sbrowser", "org.mozilla.firefox", "com.microsoft.emmx", "com.opera.browser", "com.brave.browser",
            "com.google.android.googlequicksearchbox", "com.huawei.appmarket", "com.xiaomi.market")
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
        private val RESUME_TXT = Regex("(?i)(resume( video)?|continue watching|keep watching|繼續觀看|继续观看|繼續播放)")
        /** v2.21: what must never be tapped even as a last resort (store pages are fine, downloads are not) */
        private val INSTALL = Regex("(?i)(install|download|get it|buy|purchase|subscribe|安裝|安装|下載|下载|購買|购买|立即|注册|註冊|\\$|price)")
        private val STORE_LBL = Regex("(?i)(google ?play|app ?store|play ?store|開啟商店|开启商店|商店)")
        private val BAD = Regex("(?i)(install|download|get it|buy|purchase|\\bopen\\b|learn more|visit|shop|play now|subscribe|安裝|安装|下載|下载|購買|购买|立即|前往|\\$|NT\\$|price|免費下載|google ?play|app ?store|play ?store|商店|应用商店)")
    }

    fun onWindow(pkg: String, cls: String, now: Long) {
        if (pkg == svc.packageName || pkg == "com.android.systemui") return
        // only real activities move the "foreground" (toasts, dialogs and keyboards fire the same event)
        val isAct = try { svc.packageManager.getActivityInfo(ComponentName(pkg, cls), 0); true } catch (_: Throwable) { cls.endsWith("Activity") }
        if (!isAct) return
        if (pkg != fgPkg) prevFgPkg = fgPkg
        if (pkg != fgPkg || cls != fgCls) { fgPkg = pkg; fgCls = cls; fgSince = now; BotLog.add("foreground: $pkg / $cls") }
    }

    /** called on a frame the analyzer recognised as the level: this is the game's own activity */
    fun markGame() {
        if (fgPkg.isEmpty() || STORES.contains(fgPkg) || AD_CLASS.containsMatchIn(fgCls)) return
        if (fgPkg != gamePkg || fgCls != gameCls) {
            gamePkg = fgPkg; gameCls = fgCls
            prefs.edit().putString("gamePkg", gamePkg).putString("gameCls", gameCls).apply()
            BotLog.add("game activity learnt: $gamePkg / $gameCls")
        }
    }

    enum class Ctx { NONE, AD, STORE }
    private var textCheckAt = 0L; private var textOver = false; private var textLogAt = 0L

    fun context(now: Long): Ctx {
        if (fgPkg in STORES && (prevFgPkg == gamePkg || now - lastAdSeen < 180_000)) return Ctx.STORE
        if (AD_CLASS.containsMatchIn(fgCls) && fgCls != gameCls) return Ctx.AD
        // another activity inside the game's package that isn't the game itself (an ad SDK we don't know by name)
        if (gamePkg.isNotEmpty() && fgPkg == gamePkg && gameCls.isNotEmpty() && fgCls != gameCls) return Ctx.AD
        // v1.93 (log 173854): a Meta ad (OKX) stayed on screen while the activity events already said "game" (the ad
        // activity flipped back to GGISplash within 0.4 s each time). The game's own Unity window has no text nodes at
        // all; visible text in the game's window = an ad drawn over it. Checked at most every 0.8 s.
        if (fgPkg == gamePkg && fgPkg.isNotEmpty()) {
            if (now - textCheckAt > 800) { textCheckAt = now; textOver = (adSurfaceShowing() == true) }
            if (textOver) { if (now - textLogAt > 5000) { textLogAt = now; BotLog.add("AD: text on top of the game's window -> treating it as an ad") }; return Ctx.AD }
        }
        return Ctx.NONE
    }

    // ---- one ad "episode" (from the first ad frame until the game is back)
    var episodeStart = 0L; private set
    var lastAdSeen = 0L; private set
    var rewarded = false
    private var lastAction = 0L
    private var lastBack = 0L
    private var storeBacks = 0
    private var lastStoreBack = 0L
    private val badSpots = ArrayList<Pair<Int, Int>>()
    /** v1.73: spots whose tap opened the store (kept 10 min, across episodes): never tap them again */
    private val storeSpots = ArrayList<Triple<Int, Int, Long>>()
    private var lastTapX = -1; private var lastTapY = -1; private var lastTapAt = 0L; private var lastTapAge = 0L
    private var lastTapStoreSkip = false
    private fun noteTap(x: Int, y: Int, now: Long) { lastTapStoreSkip = false; lastTapX = x; lastTapY = y; lastTapAt = now; lastTapAge = now - episodeStart }
    private val spotTries = HashMap<String, Int>()
    private var dumps = 0
    private var lastTreeSig = 0
    private var frames = 0
    var actions = 0; private set

    fun inEpisode() = episodeStart != 0L

    fun endEpisode(why: String) {
        if (episodeStart == 0L) return
        BotLog.add("AD episode over after ${(System.currentTimeMillis() - episodeStart) / 1000}s ($why), $actions actions")
        episodeStart = 0; rewarded = false; badSpots.clear(); spotTries.clear(); dumps = 0; lastTreeSig = 0; frames = 0; actions = 0; storeBacks = 0
    }

    /**
     * One step inside an ad / store. Returns the delay until the next step, or a negative number when the bot
     * should hand over to the user (status text already set by the caller from [lastNote]).
     */
    var lastNote = ""; private set

    fun step(ctx: Ctx, img: Img?, now: Long, tap: (Int, Int) -> Boolean): Long {
        lastAdSeen = now
        if (episodeStart == 0L) {
            episodeStart = now; lastAction = 0; lastBack = 0
            BotLog.add("=== AD episode start (${if (rewarded) "rewarded – Play On" else "interstitial"}): $fgPkg / $fgCls")
        }
        val age = now - episodeStart
        if (ctx == Ctx.STORE) {
            // the ad opened the store / a browser: never touch it, just go back
            if (now - lastStoreBack < 1500) return 400
            // v1.73/v1.75: our own tap opened the store. User 11/30: real skip buttons can open a page too, so a spot is
            // only remembered when the tap came in the first 15 s of the ad (before any real skip/close shows up);
            // later ones are not remembered (the install-banner check, ctaAt, still guards the corner X)
            if (lastTapAt > 0 && now - lastTapAt < 3500) {
                if (lastTapStoreSkip) BotLog.add("AD: the skip-to-store control opened the store (expected) -> BACK, still allowed next time")
                else if (lastTapAge < 15_000) {
                    storeSpots += Triple(lastTapX, lastTapY, now)
                    BotLog.add("AD: the tap at ($lastTapX,$lastTapY) ${lastTapAge / 1000}s into the ad opened the store -> never tapping there again")
                } else BotLog.add("AD: the tap at ($lastTapX,$lastTapY) ${lastTapAge / 1000}s into the ad opened the store (late: may be a real skip that opens a page) -> not remembered")
                lastTapAt = 0
            }
            storeBacks++; lastStoreBack = now
            if (storeBacks > 8) { lastNote = "廣告一直開啟商店，請手動回到遊戲"; return -1 }
            BotLog.add("AD: store/browser in front ($fgPkg) -> BACK #$storeBacks (nothing tapped there)")
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            lastNote = "廣告跳到商店 → 返回"
            return 1500
        }
        storeBacks = 0
        if (now - lastAction < 1200) return 300
        lastAction = now
        val sb = StringBuilder()
        val root = rootOfApp()
        // v1.65: dump the tree whenever its labels change (log 115221: the skip pill appeared after 15 s, long after
        // the last dump at 2 s)
        if (root != null && dumps < 10) {
            val d = dump(root); val sig = d.lines().joinToString("|") { it.substringAfter(']').trim() }.hashCode()
            if (sig != lastTreeSig) { lastTreeSig = sig; dumps++; sb.append("AD tree (${(age / 1000)}s):\n").append(d) }
        }
        if (img != null && frames < 6 && (frames == 0 || age > frames * 8000L)) { frames++; BotLog.saveFrame(svc, img, "ad", sb.toString()) }

        // 1) rewarded: a "close the video? you'll lose the reward" dialog -> keep watching
        if (rewarded && root != null) find(root) { lbl, _ -> RESUME_TXT.containsMatchIn(lbl) && !BAD.containsMatchIn(lbl) }?.let { (n, lbl) ->
            if (click(n, tap, sb, "resume '$lbl'", root)) { BotLog.add(sb.toString()); lastNote = "廣告：繼續觀看（保住復活）"; return 1500 }
        }
        // 2) a labelled close / skip control in the top or bottom strip
        if (root != null) {
            val skipOk = !rewarded || age > 30_000
            val hit = find(root) { lbl, r ->
                val parts = lbl.split('|'); val words = parts.filter { !it.startsWith("id=") }; val ids = parts.filter { it.startsWith("id=") }
                // v1.79: skip spots already used up (else the topmost refused node hides a second, real close button)
                (spotTries["n${r.centerX() / 30},${r.centerY() / 30}"] ?: 0) < 3 &&
                edge(r) && small(r) && words.none { BAD.containsMatchIn(it) } &&
                    (words.any { CLOSE_TXT.matches(it) } || ids.any { CLOSE_ID.containsMatchIn(it) } ||
                        (skipOk && words.any { SKIP_TXT.matches(it) || SKIP_GLYPH.containsMatchIn(it) }))
            }
            if (hit != null && click(hit.first, tap, sb, "node '${hit.second}'", root)) { BotLog.add(sb.toString()); lastNote = "廣告：按關閉（${hit.second.take(20)}）"; actions++; return 1500 }
        }
        // 2a) v2.22 (user 16:01: the button hides again if it is not tapped at once; it does not always open the store,
        // and even then nothing gets installed -> tap it right away). Was v2.21's last resort after 25 s + BACK.
        // v2.21 (user 12/02, log 133403 + screenshot): Unity interstitials whose only skip control also opens the store:
        // "Skip 開啟商店" ([791,135][1031,215]) and a "▶| Google Play" pill top-left (PayPal knife ad). BACK did nothing,
        // so the bot waited forever. User: opening the store is fine as long as nothing is downloaded. Last resort, after
        // BACK was tried: tap a small top-strip control labelled skip / store (never install / download / buy); if the
        // store opens, the STORE branch above only presses BACK (late taps are not remembered as bad spots).
        if (root != null && (!rewarded || age > 30_000)) {
            val hit = find(root) { lbl, r ->
                val words = lbl.split('|').filter { !it.startsWith("id=") }
                (spotTries["s${r.centerX() / 30},${r.centerY() / 30}"] ?: 0) < 2 &&
                    r.centerY() < screenH() * 0.18f && small(r) && words.none { INSTALL.containsMatchIn(it) } &&
                    words.any { SKIP_GLYPH.containsMatchIn(it) || Regex("(?i)\\bskip\\b|跳過|跳过").containsMatchIn(it) || STORE_LBL.containsMatchIn(it) }
            }
            if (hit != null) {
                val r = Rect(); hit.first.getBoundsInScreen(r)
                val key = "s${r.centerX() / 30},${r.centerY() / 30}"; spotTries[key] = (spotTries[key] ?: 0) + 1
                val ok = hit.first.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!ok) tap(r.centerX(), r.centerY())
                noteTap(r.centerX(), r.centerY(), now); actions++; lastTapStoreSkip = true
                sb.append("AD: skip-to-store control '${hit.second}' $r -> ${if (ok) "ACTION_CLICK" else "tap"} (store opens -> BACK only)\n")
                BotLog.add(sb.toString()); lastNote = "廣告：按跳過（跳到商店會按返回）"
                return 1500
            }
        }
        // 2b) v1.88 (log 160828, AppLovin interstitial, 110 s): the skip control was an UNLABELLED small clickable View
        // in the top-left corner ([28,104][145,223], a "▶|" icon). Nothing matched it by label, AdX found no X, BACK
        // did nothing. A small, roughly square, clickable node in a top corner is a skip / close button candidate.
        if (root != null && age > (if (rewarded) 30_000 else 6_000) && now - lastCornerTap > 3000) {
            storeSpots.removeAll { now - it.third > 600_000 }
            val c = cornerButton(root, now)
            if (c != null) {
                val (n, r) = c
                val key = "c${r.centerX() / 30},${r.centerY() / 30}"
                val t = (spotTries[key] ?: 0) + 1; spotTries[key] = t
                lastCornerTap = now
                val ok = n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                sb.append("AD: unlabelled corner button $r -> ${if (ok) "ACTION_CLICK" else "tap"} (try $t)\n")
                if (!ok) tap(r.centerX(), r.centerY())
                noteTap(r.centerX(), r.centerY(), now); actions++
                BotLog.add(sb.toString()); lastNote = "廣告：點角落按鈕"
                return 1500
            }
        }
        // 3) an X drawn in a corner (WebView / video ads); give it a few seconds to appear (rewarded: longer)
        if (img != null && age > (if (rewarded) 12_000 else 4_000)) {
            storeSpots.removeAll { now - it.third > 600_000 }
            val h = AdX.find(img, avoid = badSpots + storeSpots.map { it.first to it.second }, log = sb)
            // v1.73: an "X" inside a wide clickable element (install banner / CTA strip) or a node with an install /
            // buy label is not a close button
            val cta = if (h != null && root != null) ctaAt(root, h.x, h.y) else null
            if (h != null && cta != null) {
                badSpots += h.x to h.y
                sb.append("AD: corner X at (${h.x},${h.y}) lies inside $cta -> not a close button, ignored\n")
            } else if (h != null) {
                val key = "${h.x / 30},${h.y / 30}"
                val n = (spotTries[key] ?: 0) + 1; spotTries[key] = n
                if (n >= 3) badSpots += h.x to h.y          // tapped twice already, nothing happened: not the X
                sb.append("AD: tap corner X at (${h.x},${h.y}) try $n\n")
                BotLog.add(sb.toString())
                tap(h.x, h.y); actions++; noteTap(h.x, h.y, now)
                lastNote = "廣告：點角落 X"
                return 1500
            }
        }
        // 4) system BACK once the ad has run long enough (many ads accept it after their countdown)
        if (age > (if (rewarded) 35_000 else 20_000) && now - lastBack > 8000) {
            lastBack = now; actions++
            sb.append("AD: no close control found -> BACK\n"); BotLog.add(sb.toString())
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            lastNote = "廣告：按返回鍵"
            return 1500
        }
        if (sb.isNotEmpty()) BotLog.add(sb.toString())
        if (age > 150_000) { lastNote = "廣告 ${age / 1000}s 還關不掉，請手動關掉（關掉後自動繼續）"; return 2000 }
        lastNote = "廣告 ${age / 1000}s：等關閉鈕出現…"
        return 1000
    }

    /**
     * v1.72: is an ad surface on screen right now? (null = can't tell). Log 135414: a Vungle interstitial played a
     * Jelly Busters gameplay video, the picture looked like the game, the bot trusted the picture and tapped 3 times
     * inside the ad (each opened the Play Store). An ad window has a big WebView/VideoView or a close/skip/CTA node.
     */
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
            if (Regex("close|skip|call.?to.?action|cta|ad_?choice|privacy").containsMatchIn(id)) found = true
            if (Regex("(?i)^(close( ad| button)?|skip( ad)?|關閉|跳過)$").containsMatchIn(label(n).substringBefore("|id="))) found = true
            // v1.91 (log 172407): a Meta (AudienceNetworkActivity) ShopBack ad has no WebView/VideoView/close id, the picture
            // was read as the game and the bot tapped into it (Play Store opened). The game's own window (Unity) carries
            // no text at all: any visible text inside an ad SDK's window means the ad is still there.
            if (n.isVisibleToUser && (n.text?.toString()?.trim()?.length ?: 0) >= 3) found = true
            for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
        }
        return found
    }

    private var lastCornerTap = 0L
    /** v1.88: a small unlabelled clickable node in a top corner (skip / close icon without text) */
    private fun cornerButton(root: AccessibilityNodeInfo, now: Long): Pair<AccessibilityNodeInfo, Rect>? {
        val sw = screenW(); val sh = screenH()
        val q = ArrayDeque<AccessibilityNodeInfo>(); q += root; var seen = 0
        var best: Pair<AccessibilityNodeInfo, Rect>? = null
        while (q.isNotEmpty() && seen < 2000) {
            val n = q.removeFirst(); seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
            if (!n.isClickable || !n.isVisibleToUser) continue
            val r = Rect(); n.getBoundsInScreen(r)
            val w = r.width(); val h = r.height()
            if (w !in 50..230 || h !in 50..230 || w > h * 2 || h > w * 2) continue
            if (r.centerY() > sh * 0.15f) continue
            if (r.centerX() > sw * 0.22f && r.centerX() < sw * 0.78f) continue
            val l = label(n)
            if (BAD.containsMatchIn(l)) continue
            if (l.split('|').any { !it.startsWith("id=") && it.length > 3 }) continue        // has real words: step 2 judges those
            if ((spotTries["c${r.centerX() / 30},${r.centerY() / 30}"] ?: 0) >= 3) continue
            if (storeSpots.any { Math.abs(it.first - r.centerX()) < 60 && Math.abs(it.second - r.centerY()) < 60 }) continue
            if (ctaAt(root, r.centerX(), r.centerY()) != null) continue
            if (best == null || r.centerY() < best.second.centerY()) best = n to r
        }
        return best
    }

    /** v1.73: the wide clickable element (banner, CTA strip) or install/buy-labelled node containing (x, y), if any */
    private fun ctaAt(root: AccessibilityNodeInfo, x: Int, y: Int): String? {
        val q = ArrayDeque<AccessibilityNodeInfo>(); q += root; var seen = 0
        val r = Rect(); val sw = screenW(); val area = sw.toLong() * screenH()
        while (q.isNotEmpty() && seen < 1500) {
            val n = q.removeFirst(); seen++
            for (i in 0 until n.childCount) n.getChild(i)?.let { q += it }
            n.getBoundsInScreen(r)
            if (!r.contains(x, y)) continue
            val l = label(n)
            if (BAD.containsMatchIn(l)) return "'$l' $r"
            val full = r.width().toLong() * r.height() > area / 2
            if (n.isClickable && !full && r.width() > sw / 4) return "a wide clickable ${n.className?.toString()?.substringAfterLast('.')} $r"
        }
        return null
    }

    // ---- node tree helpers
    private fun rootOfApp(): AccessibilityNodeInfo? {
        val r = try { svc.rootInActiveWindow } catch (_: Throwable) { null }
        if (r != null && r.packageName?.toString() != svc.packageName) return r
        return try { svc.windows.mapNotNull { it.root }.firstOrNull { it.packageName?.toString() == fgPkg } } catch (_: Throwable) { null }
    }

    private fun screenH() = svc.resources.displayMetrics.heightPixels
    private fun screenW() = svc.resources.displayMetrics.widthPixels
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
            if (pred(l, r)) { val y = r.centerY(); if (y < bestY) { bestY = y; best = n to l } }   // the topmost one
        }
        return best
    }

    private fun click(n: AccessibilityNodeInfo, tap: (Int, Int) -> Boolean, sb: StringBuilder, what: String, root: AccessibilityNodeInfo?): Boolean {
        val r = Rect(); n.getBoundsInScreen(r)
        val key = "n${r.centerX() / 30},${r.centerY() / 30}"
        val tries = (spotTries[key] ?: 0) + 1; spotTries[key] = tries
        if (tries > 3) { sb.append("AD: $what at $r tried 3x already – skipping\n"); return false }
        // the node itself or a clickable parent that is still a small control
        var c: AccessibilityNodeInfo? = n; var depth = 0
        while (c != null && !c.isClickable && depth < 3) { c = c.parent; depth++ }
        val cr = Rect(); c?.getBoundsInScreen(cr)
        // v1.79: the clickable parent is what really gets clicked: its own label must not be install / buy / store
        if (c != null && c !== n && BAD.containsMatchIn(label(c))) {
            spotTries[key] = 99; sb.append("AD: $what sits in '${label(c)}' -> not clicking\n"); return false
        }
        val ok = c != null && c.isClickable && small(cr) && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        // v1.79: a raw tap at the label's centre lands on whatever is clickable there; inside an install banner / CTA
        // strip (or a big clickable parent) that is the ad itself -> never tap blind there
        if (!ok) {
            val cta = if (root != null) ctaAt(root, r.centerX(), r.centerY()) else null
            if (cta != null || (c != null && c.isClickable && !small(cr))) {
                spotTries[key] = 99
                sb.append("AD: $what at $r not clickable by itself and lies inside ${cta ?: "a big clickable area $cr"} -> not tapping\n")
                return false
            }
        }
        sb.append("AD: click $what at $r -> ${if (ok) "ACTION_CLICK" else "tap"} (try $tries)\n")
        if (!ok) tap(r.centerX(), r.centerY())
        noteTap(r.centerX(), r.centerY(), System.currentTimeMillis())
        actions++
        return true
    }

    private fun dump(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder(); val r = Rect()
        fun rec(n: AccessibilityNodeInfo, d: Int) {
            if (sb.length > 6000) return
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
