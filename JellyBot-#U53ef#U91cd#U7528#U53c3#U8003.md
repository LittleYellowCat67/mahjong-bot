# JellyBot 可重用參考（已隨 MahjongBot 原始碼保存）

`reference/JellyBot-v2.31-src.zip` 是完整 JellyBot v2.31 來源封存。日後把 MahjongBot 原始碼包交給新的 AI 即可，不需要另外再傳 JellyBot。

## 已直接沿用

- `CaptureService`：MediaProjection、最新幀擷取、前景服務。
- `AdCloser` / `AdX`：前景 activity 判斷、控件樹 Close/Skip、邊緣 X 偵測、拒點安裝／商店區。
- `Recorder`：H.264、廣告／彈窗剪接、結束時裁切、Movies 匯出。
- `BotService` 基礎：無障礙手勢、浮窗、前景廣告優先處理、手勢取消紀錄。
- `MainActivity` 的螢幕擷取與設定流程。

## 可繼續借鑑，但不可直接複製為麻將策略

- `BotLog`：incident frame、trace jsonl、偏好設定與完整匯出格式。
- `app/src/test/.../ReplayTest` 與 `tools/replay_prep.py`：把實機 log 做成可重播測試。
- `TapGuard`：點擊後確認畫面改變、失敗後再試與黑名單的策略。
- `Palette`：較穩定的顏色分類工具。

## 明確不沿用

`Analyzer` 的 Jelly 盤面格、`Planner`、`TimedSim`、`Belt`、`LevelMemory`、`Ropes`、`SeatReserve` 等，都是 Jelly Busters 的輸送帶或座位規則，不能套到 Vita 麻將。

## 本版新增的 Vita 規則

- `牌數 3~5 且 unit < 90` 代表 Out of space 彈窗內的縮小示意牌；不進行盤面規劃。
- 一律點 Restart 中心 `(360,1090)`，不點 Revive。
- 每次重開清空本局黑名單與托盤模型。

## v2.0 新增借鑑（概念改寫，未複製程式）

- `Palette`：封閉參考集合＋「最佳 < 上限 且 次佳 ≥ 1.6×最佳」才分類，否則回傳 null。
  → `TileBank`：內建 36 種牌面樣本，`距離 ≤18 且 次佳 − 最佳 ≥ 6` 才算確定（SURE），其餘不確定、不拿來配對。
- `Planner.solve`：明確區分 solved / time up / no solution in the model，並以 `seen` 狀態雜湊避免重複搜尋。
  → `Planner`：(已拿走的牌, 托盤, 剩餘深度) 記憶化；搜尋上限只影響「挑哪一步」，絕不產生死局判斷。
- `BotService` 的 doomed 判斷「只記錄、繼續玩」，DEAD END 以「一段時間沒有進展」判定。
  → 死局只來自規則上可證明的狀態（托盤 3 張單牌、可點牌全部確定且都不能配），且需兩次獨立分析一致；
    另有「連續 25 輪沒有進展」的防呆。
- `ReplayTest` + 匯出的 frames：→ `ReplayLogTest` 與 20 張 log 截圖的回歸測試。

## 評估後不採用

- `LevelMemory`（記住牌組順序）：Vita 每次重開會重新洗牌（log 中同一關重開後盤面不同），記憶無效。
- `TimedSim` / `Belt` / `SeatReserve`：輸送帶與座位規則，麻將托盤沒有對應機制。
- `TapGuard` 的整套保留／延遲機制：麻將是靜態盤面，以「點擊後核對托盤張數變化」即可涵蓋（已實作）。
- ML Kit OCR（JellyBot 用於讀數字）：牌面是固定圖案，樣本比對更快、更可控，且不需新依賴。
