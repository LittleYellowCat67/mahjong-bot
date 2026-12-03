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
