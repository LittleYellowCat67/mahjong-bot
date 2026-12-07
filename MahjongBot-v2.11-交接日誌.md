# MahjongBot 交接日誌（截至 v2.11，2026-12-07）

給下一個對話的 Claude。這份交接包和 `MahjongBot-v2.11-src.zip` 一起上傳。先讀這份，再讀 src.zip 裡的 `更新-v2.11.md`、`更新-v2.10.md`、`更新-v2.9.md`、`更新-v2.8.md`。

## 0. 使用者與合作方式

- 使用者：Albert，用手機操作，回覆用**繁體中文**。
- 他的要求：
  - 一次完成所有修改並直接給成品，不要只給方案，也不要分階段問確認。
  - 每輪交付「修改完成的 src.zip ＋ 說明（開發日誌 PDF 或 md）」。
- APK 由他自己的 GitHub Actions（`.github/workflows`）建置；沙箱沒有 Android SDK，無法建 APK，也不能跑實機。
- 他會回傳實機 log（`mahjongbot_log_YYYYMMDD_HHMMSS.zip`，內含 `log.txt` 和 `frames/*.jpg`），也會傳截圖。
- 每次都要用 log 找出實際發生了什麼，並在說明中寫出時間點和證據。
- 參考專案：
  - BlockBlastBot v3.16：懸浮介面、縮時錄影、重開遊戲。
  - JellyBot：舊的 bot，已停止開發，AdCloser 的來源。

## 1. 專案概要

- 遊戲：Vita Mahjong（tile match 類）。點「可點的牌」（沒被壓住）會送進下方托盤，托盤裡 2 張同種就消去。托盤容量通常是 4，滿了就 Out of space 輸掉。
- 技術：Android AccessibilityService（點擊、讀廣告節點）＋ MediaProjection 擷取（CaptureService）＋ MediaCodec 縮時錄影（Recorder）。
  - Kotlin 1.9.24，compileSdk/targetSdk 34，minSdk 30，套件 `tw.mj.bot`。
- 實機：vivo V2446、Android 16，實際螢幕 720×1600（displayMetrics 回報 720×1457）。
- 所有影像分析都把截圖縮到**寬 720** 的座標系；點擊時乘上 `s.k`。
- 版本：`BuildInfo.VERSION = "2.11"`，`app/build.gradle.kts` 的 versionCode 18、versionName "2.11"。下一版要兩處一起改。

## 2. 版本歷程（一行一版）

| 版本 | 重點 |
|---|---|
| 1.1～1.5 | 基本流程、省電、辨識修正、Out of space 與重開、成對優先 |
| 2.0 | 牌面辨識重做、死局分級、規劃器記憶化 |
| 2.1 | 按 Restart、過關進下一關、版面記憶、縮時錄影 |
| 2.2 | 補漏牌、立體層數、IQ 加分牌、按鈕判斷 |
| 2.3 | 格點模型掃描（LatticeScan）判斷層關係 |
| 2.4 / 2.5 | 彩色圖片牌偵測、企鵝圖片牌、牌局身分（DealIdentity）、嘗試經驗圖（Experience） |
| 2.6 | 廣告卡死（改用手勢點、像素找 ▶\| 圖示）、未捕捉例外造成程序消失、崩潰記錄、看門狗 |
| 2.7 | 記憶牌、懸浮控制列＋資訊面板、關卡 OCR、首頁辨識與同步關卡、各階段耗時、全解析度縮時＋疊加、卡住不出牌兩個根因、評分彈窗 X、收尾圖片牌偵測 |
| 2.11 | 牌的上緣：上層陰影線（`Vision.refineTop`）、圖片內框規則只限內層不超過外層右緣；線上種類不從格點補出的牌或有接縫（`Tile.seam`）的牌單張建立；點擊核對只用看得到托盤、非全黑的截圖；螢幕擷取已知全黑就一直用無障礙截圖（350 ms 間隔）；換關丟掉線上種類後重新辨識 |
| 2.10 | 全黑時分辨「廣告」和「遊戲自己的畫面截不到」（`AdCloser.gameWindowOnly`）：後者滑掉重開遊戲（最多 2 次後停止）；不知道遊戲套件時用 `GAME_PKG`；螢幕擷取全黑改用畫面中段判斷、試無障礙截圖 |
| 2.9 | 畫面分類 `Screens.scene`（首頁、關卡、離開對話框 QUIT、關卡選單 OPTIONS、結果、彈窗、全黑）、首頁紙窗誤判修正、只點 X 不按 Quit、首頁不按返回鍵、同步關卡改用畫面分類、強制重開時從最近使用的 App 滑掉遊戲 |
| 2.8 | 廣告細 X 逐像素搜尋、Meta 全黑廣告（受保護視窗）與 Close Ad、收尾衣櫃圖片牌、最後手段放寬、托盤讀不到的牌（hiddenTray）、重開前存原尺寸盤面、重開遊戲翻頁找圖示 |

## 3. 檔案地圖（app/src/main/java/tw/mj/bot）

| 檔案 | 行數 | 作用 |
|---|---|---|
| BotService.kt | 1594 | 主迴圈 `loop()`、點擊、重開、同步關卡、懸浮介面、錄影控制、看門狗 |
| Vision.kt | 1030 | `Vision.analyze(img)` → `Analysis`（牌、托盤、trayCap、trayVisible、looksLikeOutOfSpace）；`trayVisible`、`loneTiles` |
| LatticeScan.kt | 472 | 格點模型補牌、判斷層 |
| Planner.kt | 500 | 規劃（`Plan.status`：MATCH、SAFE、PROBE、RECHECK、NO_SAFE_MOVE、NO_TILES…） |
| Recognizer.kt | 139 | 牌面分類 → `RecFrame(a, rec, type, guessed, tray, memBack)` |
| TileBank.kt | 360 | 牌面圖庫（assets/tiles.bin），可線上學新牌 |
| Screens.kt | 206 | `scene`（v2.9）、`quitDialog`、`options`、`primaryButton`、`outOfSpace`、`isHome`、`levelNumber`、`dialogClose` |
| LevelOcr.kt | 151 | 按鈕上「Level N」的數字辨識（Poppins 模板） |
| MemoryTiles.kt | 126 | 記憶牌狀態：背面判斷、已知圖案、pairTap、exploreTap |
| PhaseClock.kt | 132 | 各階段耗時 `PhaseClock`、面板統計 `RunStats` |
| AdCloser.kt / AdX.kt / AdRules.kt | 917 | 廣告關閉（v2.6 大改；v2.8：AdX.blackout／blindClose、逐像素 X、AD_HOST 視窗、Close Ad 信任） |
| Recorder.kt / RecMath.kt | 313 | 縮時錄影、疊加 `RecOverlay`、位元率 |
| CaptureService.kt | 204 | MediaProjection 擷取、啟動錄影（全解析度失敗退一半） |
| Logger.kt | 216 | log.txt、背景存截圖、匯出 zip |
| Experience.kt / LayoutMemory.kt / DealIdentity.kt | 407 | 同一局重試的經驗與版面記憶 |
| MainActivity.kt | 213 | 設定頁：倍速 1～100、面板開關、開始時同步、手動指定關卡等 |

## 4. 主迴圈流程（BotService.loop）

1. 輪詢 sleep（POLL_FAST 120 / SLOW 350 ms）。
2. 處理廣告：`ads.step()`，計入 `stats.adMs`，`PhaseClock.AD`。
3. 截圖（`shoot`）。
4. 等畫面穩定：簽章 / focusSig；點擊後最多等 1.5 秒讓被點的牌動起來。
5. v2.8：畫面全黑（`AdX.blackout`）持續 2.5 秒 → `ads.noteBlackout`，下一輪進廣告處理。
6. 偵測 Out of space 彈窗（`Screens.outOfSpace`）。
7. `Vision.analyze`。
8. 若 `looksLikeOutOfSpace` 且看不到托盤 → OOS 處理。
9. `Recognizer.recognize`。
10. 黑名單管理：key = trayN×1000 + pairs，key 變了就清；黏性黑名單 `stuckTaps`（同一張 2 次沒反應，要等已消對數改變）。
11. 核對記憶牌：`pendingFlip`、`pendingAuto`，然後 `memTiles.apply(rf)`。
12. 核對上一下點擊：同位置還有牌、托盤沒變 → 沒反應 → 黑名單，再多等 0.5 秒。v2.8：牌已離開盤面但托盤沒變多（放入時）→ 記進 `hiddenTray`；托盤比預期多 → 從 `hiddenTray` 拿掉。`trayN` = 畫面張數 + hiddenTray。
13. 收尾後備：`loneTiles`。
14. 非關卡畫面（看不到托盤連續 2 次，或沒牌）：
    - 過關判斷：這一關最多 ≥ 6 張，而且消過一對或點過 ≥ 3 次。
    - 主要按鈕：OCR 出 Level N 寫進 `stats.pendingLevel`。
    - 評分彈窗 X。
    - 卡住時的升級處理。
15. 回到關卡畫面：新關卡就 `stats.newLevel`。
16. 同步關卡：手動 ▶ 的第一個關卡畫面，或按了 ⟳ → `syncLevel()`。
17. 記憶牌處理：pairTap → exploreTap → 規劃器。
18. 規劃（先設 `Planner.hiddenTray`）、點擊（背面記憶牌只翻開）、`last = LastTap`、`POST_TAP_MS` 150。

每一步的 log 會多一行 `耗時 …ms：各階段(百分比)`；每 50 步印 `★ 累計`；過關印本關統計。

## 5. 重要座標與門檻（寬 720 座標）

- 托盤：x 190～530、y 152～262。`trayVisible` 檢查 x 505～560、y 180/207/235 的橘色邊框或綠、藍、紫光暈。
- 重開：選單 (668,110) → Restart (565,1307)。Out of space 的後備 Restart 點 (360,1015)。
- 返回鍵 (50,108)（同步關卡用；使用者 12/07 截圖的關卡畫面左上角確實是返回箭頭）。
- 首頁按**系統**返回鍵會跳出「Quit / Are you sure you want to quit?」：X 在 (660,557)，Quit 按鈕 (132,848)-(584,960) **絕不能按**。
- 關卡選單 Options：X (662,253)，Restart 按鈕 (498,1273)-(632,1334)。
- 資訊面板：螢幕 x = 1.1% 寬、y = 9.2% 高。控制列預設 (30% 寬, 91.5% 高)，拖動後存 prefs `barX/barY`。
- 記憶牌背面：平均 RGB 約 (130,26,27)；條件是 R 60～210、G 與 B < 80、R ≥ 2.2G，深紅比例 ≥ 80%，標準差 < 28。
- Meta 廣告 Close Ad：節點 [612,81][720,135]，全黑時盲點 (666,108)（`AdX.blindClose`）。AppLovin 結束畫面 X：(667,110)、筆畫 2～3 px。
- prefs 鍵：`panel`、`syncOnStart`、`levelOverride`（下次開始套用一次）、`levelNo`（記住的關卡）、`barX`、`barY`、倍速等。

## 6. 沙箱測試環境（v2.8 起放在 src.zip 的 `tools/sandbox/`，見那裡的 README）

v2.8 實際做法（舊的 kbuild26／kcheck26 腳本沒有隨交接包上傳，Maven Central 被擋 403）：
- `tools/sandbox/kc.sh`：kotlin-compiler-embeddable 直接編譯。`tc.sh`：把 `stubs-src` 編成 stub jar，對全部主程式型別檢查（Kotlin 2 與 `-language-version 1.9 -api-version 1.9`）。
- v2.11 共 144 項測試全過（約 80 秒，`-Xmx3g`）。單張截圖分析：`ShotTool.kt`（Vision→Recognizer→Planner）。
- 以下是 v2.7 時的說明，供參考：

沙箱的 `/opt/gradle-8.14.3/lib` 裡有 kotlin-compiler-embeddable 2.0.21、junit 4.13.2、hamcrest。

- `kbuild26.sh <root> <新的輸出資料夾>`：編譯「不 import android」的主程式和全部測試。
  - 跑測試：`java -cp out:$G/kotlin-stdlib-2.0.21.jar:$G/junit-4.13.2.jar:$G/hamcrest-core-1.3.jar org.junit.runner.JUnitCore tw.mj.bot.XxxTest`
  - v2.7 共 124 項全過，全部跑完約 70 秒，需要 `-Xmx3g`。
- `kcheck26.sh <root> <out> [-language-version 1.9 -api-version 1.9]`：所有主程式對 Android stub 做型別檢查。
  - stub 在 `stubs26/src`，重建方法：`javac -nowarn -d cls $(find src -name "*.java") && (cd cls && jar cf ../android-stubs.jar .)`。
  - 腳本裡寫死 `/home/claude/stubs26`，路徑不同要改。
  - 用到新的 Android API 時要先補 stub。
- `kfuzz.sh <root> <out>`，配合環境變數 `EXTRA=工具.kt`：編譯純程式加一支分析工具。
  - `kt4/` 裡有 OcrTool（按鈕、首頁、托盤、關卡）、ShotTool（每張牌 F/C/S、MEM、種類，要加 `-Dbank=app/src/main/assets/tiles.bin`）、LoneTool、StallTool（tiles、trayN、trayVisible、oosLike）。
- 注意：
  - 沙箱擋 `rm -rf` 加變數或萬用字元，每次都用新的輸出資料夾。
  - 測試截圖放在 `app/src/test/resources/frames`（盤面幀；`ScreensTest` 會要求這裡每張都**沒有**主要按鈕）或 `screens`（結果畫面、首頁、彈窗）。
- PDF：reportlab 無法嵌入 Noto CJK（CFF 字型）。改用 `google-chrome --headless=new --no-sandbox --print-to-pdf` 把 markdown 轉成的 HTML 印成 PDF（python `markdown` 套件可用）。
- 打包：`zip -qr X.zip MahjongBot -x "MahjongBot/.git/*" "*/build/*"`，保留 `.github`。打包後要從乾淨解壓再型別檢查和編譯一次。

## 7. 待實機確認 ／ 已知風險

v2.11 新增：
- J. 這支手機的螢幕擷取（MediaProjection）一直是黑的，靠無障礙截圖；縮時影片可能是黑的（錄影只能用螢幕擷取）。
- K. 功夫熊貓活動盤面：左上角被別張牌蓋住的牌（熊貓 x2、糖果罐、白板）偵測不到 → 它們下面的牌被當成可點、牌面混雜。離線重跑還剩 2 種假的線上種類（都來自 (480,821)）。
- L. 這個盤面有很多暗紅色記憶牌背面，bot 只認得 1～3 張，沒查。
- M. `Vision.dbg`（除錯範圍）和 `tools/sandbox` 的 Draw／Seq 工具可以畫出偵測框、依序重跑學新牌（見 v2.11 開發日誌）。

v2.10 新增：
- I. 12/06、12/07 的「黑畫面」其實是遊戲視窗截不到（重開遊戲才恢復）。要確認：滑掉重開是否有效、無障礙截圖是否也全黑（log：`遊戲畫面截不到`、`無障礙截圖`）。若重開也沒用，可能是系統的螢幕共用保護。

v2.9 新增：
- F. 同步關卡的實機流程、返回首頁時有沒有別的確認框（`同步：畫面＝`、`sync_fail`）。
- G. 強制重開遊戲時「最近使用的 App → 往上滑」在 vivo 上是否有效（`關掉遊戲`）。
- H. 廣告處理中截圖是遊戲畫面就視為廣告結束（同一前景活動 10 秒內）：若有廣告畫在遊戲活動上、又被誤判成遊戲畫面，會晚最多 10 秒才處理。

v2.8 新增：
- A. Meta 全黑廣告：盲點 (666,108)、8 秒後返回鍵、45 秒重開遊戲的實際效果（搜尋 `畫面全黑`、`blind tap`）。若盲點沒用，考慮先按返回鍵。
- B. `hiddenTray`：若托盤其實沒有那張牌（誤判），規劃器會多保守一格；看 `看不到的` 相關訊息和 `x_*_dead.jpg`。
- C. Vision 的「從上方伸進來的牌」現在要求邊線延伸到牌的上緣之上；若出現「被壓住的牌被當成可點、點了沒反應」，先查這裡。
- D. 最後手段放寬到「最佳猜測在托盤、距離 ≤ 70」：點錯 = 托盤滿 = Out of space（和重開等價）。
- E. 12/06 log 裡 (212,563) 那張牌在 4 次重開中都「最像托盤裡的那一種」，原因未確認（截圖已被蓋掉）。下次看 `x_*_dead.jpg`。

v2.7 留下的：

1. 返回鍵 (50,108) 是否正確？離開關卡會不會跳確認框？同步流程遇到單一主要按鈕會直接按，可能按到「繼續遊戲」之類的按鈕。看 log 的 `=== 同步關卡` 段和截圖 `sync_home` / `sync_fail`。
2. 記憶牌：托盤只剩 1 格時，翻同種第二張的實際行為（目前保守：至少空 2 格才翻）。另外，翻開的牌被辨識成的種類是否穩定？記錯時會 `forget` 後重新記。
3. 全解析度錄影：vivo 編碼器是否接受？看 `recorder: started 720x1600`，或 `full-res failed → half resolution`。也要看檔案大小和畫質。
4. 資訊面板位置是否擋到特殊關卡（大牌、記憶牌）的東西。
5. 新的 Out of space 判斷完全依賴 `trayVisible`。若遇到彈窗沒變暗、托盤還看得到的版本，就會漏判（舊的保底機制還在：托盤滿了之後連續沒按鈕時的處理）。
6. `loneTiles` 只在「看得到托盤、沒偵測到牌、托盤還有 2 格以上空位」時點，最多 6 次；其他特殊大牌關卡未驗證。
7. 黏性黑名單：若某張牌一直沒反應、又一直沒消對，規劃器可能走到 NO_SAFE_MOVE → 重開。這是預期行為。

## 8. 下一輪建議起手式

1. 解壓 src.zip 到新資料夾，`git init` 建一個基準 commit，方便看差異。
2. 重建 stub 和腳本，先跑一次全部測試，確認環境正常（124 項）。
3. 讀使用者新的 log（注意：frames/ 只保留最後 120 張盤面截圖；`x_*` 是廣告與重開前盤面，另外保留）：
   - 用 `grep -n "間隔="` 找超過 4 秒的空檔。
   - 看 `耗時` 行的階段佔比，找出瓶頸（v2.7 新增的資料）。
   - 看 `=== 過關`、`=== 第 N 關開始`、`同步關卡`、`記憶牌` 等關鍵字。
4. 修完：補測試 → 型別檢查（Kotlin 2 和 1.9）→ 升版本 → 寫 `更新-vX.md` → 開發日誌 PDF → 打包並驗證。
