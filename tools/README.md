# tools/

## tile_labels.csv

內建圖庫（`app/src/main/assets/tiles.bin`）的人工核對標註，來源為 2026-12-03 的 13 份實機 log。

| 欄位 | 說明 |
|---|---|
| session | log 資料夾名稱末 6 碼（`mahjongbot_log_20261203_184916` → `184916`） |
| frame | `frames/` 中的截圖編號（= log 中的步數） |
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
