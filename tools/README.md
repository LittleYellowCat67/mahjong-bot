# tools/

## tile_labels.csv

內建圖庫（`app/src/main/assets/tiles.bin`）的人工核對標註，來源為 2026-12-03 的 13 份實機 log。

| 欄位 | 說明 |
|---|---|
| session | log 資料夾名稱末 6 碼（`mahjongbot_log_20261203_184916` → `184916`） |
| frame | `frames/` 中的截圖編號（v2.0 以前 = log 中的步數；v2.1 起為全域遞增編號，以 log 的 `截圖=` 欄位為準） |
| kind | `board` 盤面牌、`tray` 托盤格 |
| index | 托盤格 0~3（盤面牌為 Vision 的索引，僅供參考） |
| l, t | 牌在寬 720 截圖中的上緣左端（托盤為格子左上角） |
| label | 遊戲牌種：`D1`~`D9` 筒、`B1`~`B9` 條、`W1`~`W3` 萬、`DR` 中、`DG` 發、`DW` 白、`F_*` 花（每種圖案各自一種） |

標註流程：Vision 取出所有完整牌面 → 過度分群 → 逐群人工命名 → 依最近樣本指派全部牌面 → 依距離由遠到近逐張目視核對
（並修正二萬/三萬 11 張誤標）→ 托盤縮圖另外補標。花牌是否可互配已由遊戲行為確認（同色不同圖案不能配）。

## 重建圖庫

```
./gradlew :app:testDebugUnitTest --tests '*BankBuildTool*' -DbankLogs=/path/to/folder_with_mahjongbot_log_dirs
```

## 重播一份 log

```
./gradlew :app:testDebugUnitTest --tests '*ReplayLogTest*' -Dreplay=/path/to/mahjongbot_log_YYYYMMDD_HHMMSS
```

## sim_world_level.txt 與策略模擬器（v2.1）

`sim_world_level.txt` 是 log 中「同一關」（開局 19 張，2026-12-03／04 共 32 次嘗試）合併出的版面：
每張牌的位置、壓住它的牌（畫面上的幾何關係）、以及「拿掉哪一張之後它才出現」（依 log 的點擊紀錄）。
合併後 67 個位置、開局可見 19 張（與實機開局畫面相同）。牌種不在檔案裡：模擬時每局隨機成對洗牌。

```
./gradlew :app:testDebugUnitTest --tests '*StrategySimTool*' -DsimSessions=75 -DsimAttempts=8 -i
```

比較 v2.0 搜尋、v2.1 評估、v2.1 + 版面記憶（同一組洗牌，600 局）。這是模擬，不是實機結果；
規則與可見資訊照實機，但辨識在模擬裡是完美的，也沒有廣告、動畫等干擾。

## 稽核 log：有沒有該消沒有消（v2.2）

```
./gradlew :app:testDebugUnitTest --tests '*LogAuditTool*' -DauditLogs=/path/to/folder_with_mahjongbot_log_dirs -i
```

用目前的偵測、辨識、規劃重播每一份 log 裡還留著截圖的決策畫面，印出：

1. 當時 bot 的決定 → 現在的規劃（例如「NO_SAFE_MOVE → MATCH」= 當時判死局、現在找得到配托盤）。
2. 當時「點了而且成功」的牌，現在被判成被壓住／被夾住的張數——這些牌一定可點，**必須是 0**；不是 0 代表規則有錯，會列出截圖。
3. IQ 加分牌：偵測到幾張、可點的有幾張辨識確定。

2026-12-03／04 的 16 份 log（103744、104736 的截圖上有舊版畫的框，排除；102152、102747、102832 沒有截圖）：893 個決策畫面、成功點擊 739 張 → 被壓住 0、被夾住 0。

v2.3 起另外印出：

4. 當時「點了沒反應」（托盤張數沒變）的牌，現在有幾張判成不可點（被壓住或被夾住）；仍判成可點的會列出截圖。
5. 邊線偵測找到幾張、格點掃描補上幾張（每幀平均）。

2026-12-05 的 log（141213，保留 120 張截圖）：成功點擊 106 張 → 被壓住 0、被夾住 0；點了沒反應 5 張 → 現在 5 張都判成不可點；
每幀平均邊線 20.1 張＋格點掃描 17.5 張。
