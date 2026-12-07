# 沙箱用工具（v2.8 起放在這裡，不必再重建）

沙箱沒有 Android SDK，Maven Central 也被擋（403），所以用手寫的 Android stub 做型別檢查。

| 檔案 | 用途 |
|---|---|
| `kc.sh <out> <檔案...>` | 用 `/opt/gradle-8.14.3/lib` 裡的 kotlin-compiler-embeddable 2.0.21 編譯；`EXTRACP=` 加 classpath |
| `tc.sh <專案根> <out> [-language-version 1.9 -api-version 1.9]` | 先把 `stubs-src` 編成 `android-stubs.jar`，再對全部主程式型別檢查（stub 位置用環境變數 `STUBS`，預設 `/home/claude/stubs`，把 `stubs-src` 複製成 `$STUBS/src`） |
| `stubs-src/` | Android API stub（Java），用到新的 API 時在這裡補 |
| `ShotTool.kt` | 一張截圖跑 Vision → Recognizer → Planner，印出牌、托盤、規劃（`java ShotToolKt tiles.bin 截圖...`） |
| `XFindTool.kt` | 對截圖跑 `AdX.find`（廣告 X） |
| `BlackoutTool.kt` | 對截圖跑 `AdX.blackout`（受保護視窗全黑） |

純程式＋全部測試：
```
PURE=$(grep -L "^import android" app/src/main/java/tw/mj/bot/*.kt)
./kc.sh out $PURE app/src/test/java/tw/mj/bot/*.kt
cd app && java -Xmx3g -cp out:$G/kotlin-stdlib-2.0.21.jar:$G/junit-4.13.2.jar:$G/hamcrest-core-1.3.jar org.junit.runner.JUnitCore tw.mj.bot.XxxTest
```
測試要在 `app/` 目錄執行（讀 `src/test/resources`、`src/main/assets`）。輸出中文要加 `-Dstdout.encoding=UTF-8`。

v2.11 新增：
| 檔案 | 用途 |
|---|---|
| `DrawTool.kt` | 把偵測到的牌框畫在截圖上（紅＝可點、藍＝被壓、橘＝被夾，虛線＝格點補的）：`java DrawToolKt tiles.bin 截圖 輸出.png` |
| `SeqLearnTool.kt` | 依序跑一串截圖（模擬實機學新牌），印出每次建立線上種類的位置，並輸出學到的種類圖：`java SeqKt tiles.bin 輸出.png 截圖...` |
| `VisionDbgTool.kt` | 設定 `Vision.dbg` 範圍，印出該範圍內的上緣與種子：`java DbgKt 截圖 x0 y0 x1 y1` |
