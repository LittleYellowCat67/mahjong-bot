package tw.mj.bot

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var state: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.init(this)
        Diag.installCrashHandler(this)
        val p = getSharedPreferences("cfg", 0)
        // v1.3：本版以辨識品質與完整實機紀錄優先，升級後恢復錄影。
        if (!p.getBoolean("performanceDefaultsV13", false)) {
            p.edit().putBoolean("record", true).putBoolean("performanceDefaultsV13", true).apply()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        root.addView(TextView(this).apply {
            textSize = 16f
            text = "1. 到無障礙設定開啟 MahjongBot\n" +
                "2. 要錄影的話，按「開始螢幕擷取」並同意（每次開機或重開 App 都要再按一次）。" +
                "vivo 在打開相簿、設定等「隱私應用程式」時會遮擋／停止螢幕共用：通知欄出現「已遮擋隱私應用程式」時按「繼續共用」，" +
                "被停止了就回來再按一次「開始螢幕擷取」\n" +
                "3. 進入 Vita 麻將關卡，按懸浮的 ▶ 開始、■ 停止（按住可拖動）\n" +
                "4. 有問題就按「匯出並分享 log」（也會存一份在「下載」）\n"
        })
        state = TextView(this).apply { textSize = 15f }
        root.addView(state)
        root.addView(Button(this).apply {
            text = "開啟無障礙設定"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        root.addView(Button(this).apply {
            text = "開始螢幕擷取（錄影用）"
            setOnClickListener {
                if (CaptureService.instance != null) Toast.makeText(this@MainActivity, "螢幕擷取已在執行，同意後會重新開始", Toast.LENGTH_SHORT).show()
                val mpm = getSystemService(MediaProjectionManager::class.java)
                val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else mpm.createScreenCaptureIntent()
                @Suppress("DEPRECATION") startActivityForResult(i, 1)
            }
        })
        root.addView(Button(this).apply {
            text = "停止螢幕擷取"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)); refresh() }
        })
        root.addView(CheckBox(this).apply {
            text = "錄影（縮時，截圖拼成；只錄關卡；過關和手動停止保留，輸掉的那局刪除；存到 影片/Movies/MahjongBot）"
            isChecked = p.getBoolean("record", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("record", c).apply() }
        })
        // v2.3（使用者 12/05）：倍速改成自己填（1～100），見 SpeedSetting
        SpeedSetting.addTo(this, root, p)
        root.addView(CheckBox(this).apply {
            text = "自動關廣告（只按關閉／Skip／角落 ✕，不點安裝、商店）"
            isChecked = p.getBoolean("adClose", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("adClose", c).apply() }
        })
        root.addView(CheckBox(this).apply {
            text = "Out of space 時改按免費 Revive（預設不勾：一律按 Restart。勾選後只在有「Free」標籤時按 Revive，確認沒有安全的步時也會故意放滿托盤來使用它；絕不按 Skip this level）"
            isChecked = p.getBoolean(BotService.REVIVE_KEY, false)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean(BotService.REVIVE_KEY, c).apply() }
        })
        root.addView(CheckBox(this).apply {
            text = "過關後自動進下一關（按結果畫面、Daily Victories、首頁的主要按鈕）"
            isChecked = p.getBoolean("autoNext", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("autoNext", c).apply() }
        })
        root.addView(CheckBox(this).apply {
            text = "版面記憶（同一關重開後記住被蓋住的牌在哪，用來挑步）"
            isChecked = p.getBoolean("memory", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("memory", c).apply() }
        })
        // v2.6：卡住時自動恢復
        root.addView(CheckBox(this).apply {
            text = "自動開回遊戲（停在桌面／商店 20 秒以上、廣告 100 秒以上關不掉、非關卡畫面卡住時重新開啟遊戲；30 分鐘最多 6 次）"
            isChecked = p.getBoolean(BotService.RELAUNCH_KEY, true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean(BotService.RELAUNCH_KEY, c).apply() }
        })
        root.addView(CheckBox(this).apply {
            text = "執行中被系統關掉後自動繼續（無障礙服務重新連上 8 秒後自動按 ▶；30 分鐘最多 3 次）"
            isChecked = p.getBoolean(BotService.AUTO_RESUME_KEY, true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean(BotService.AUTO_RESUME_KEY, c).apply() }
        })
        // v2.7：懸浮介面與關卡同步
        root.addView(CheckBox(this).apply {
            text = "顯示資訊面板（左上角：第幾關、這關時間、總時間、廣告時間；也會畫進縮時影片）"
            isChecked = p.getBoolean(BotService.PANEL_KEY, true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean(BotService.PANEL_KEY, c).apply()
                Toast.makeText(this@MainActivity, "重新開啟無障礙服務後生效", Toast.LENGTH_SHORT).show() }
        })
        root.addView(CheckBox(this).apply {
            text = "按 ▶ 開始時若在關卡中：先重開 → 回首頁 → 重新進入（盤面從頭開始、讀出關卡編號）"
            isChecked = p.getBoolean(BotService.SYNC_KEY, true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean(BotService.SYNC_KEY, c).apply() }
        })
        root.addView(TextView(this).apply { text = "目前關卡（讀不到時手動指定，下次按 ▶ 時套用；留空 = 自動）：" })
        root.addView(android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = p.getInt("levelNo", 0).takeIf { it > 0 }?.let { "目前記錄：第 $it 關" } ?: "例如 12"
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    val n = e?.toString()?.toIntOrNull()
                    if (n != null && n in 1..99999) p.edit().putInt(BotService.LEVEL_KEY, n).apply()
                    else p.edit().remove(BotService.LEVEL_KEY).apply()
                }
            })
        })
        root.addView(Button(this).apply {
            // v2.1：學到的新牌（圖庫沒有的圖案）會存檔沿用；學錯時可以清掉重學
            text = "清除學到的新牌（目前 ${TileBank.onlineClasses} 種）"
            setOnClickListener {
                // v2.6：bot 執行中不能清（主迴圈正在讀寫同一份資料，清到一半會讓辨識出錯）
                if (BotService.isRunning) {
                    Toast.makeText(this@MainActivity, "請先按懸浮的 ■ 停止 bot 再清除", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                TileBank.resetOnline()
                java.io.File(filesDir, BotService.LEARNED_FILE).delete()
                text = "清除學到的新牌（目前 0 種）"
                Toast.makeText(this@MainActivity, "已清除；之後遇到圖庫沒有的牌會重新學", Toast.LENGTH_SHORT).show()
            }
        })
        // v2.2：IQ 加分牌（右上角藍色緞帶）是否能和一般的同種牌消去：bot 第一次遇到會自動測試並記住
        IqBadge.fromPref(p.getInt(IqBadge.PREF_KEY, 0))
        val iqText = TextView(this).apply { text = "IQ 加分牌：" + IqBadge.describe() }
        root.addView(iqText)
        root.addView(Button(this).apply {
            text = "重新測試 IQ 加分牌"
            setOnClickListener {
                p.edit().putInt(IqBadge.PREF_KEY, 0).putInt(IqBadge.PREF_KEY + "Fails", 0).apply()
                IqBadge.same = null
                iqText.text = "IQ 加分牌：" + IqBadge.describe()
                Toast.makeText(this@MainActivity, "下次遇到加分牌會再測一次", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(TextView(this).apply {
            text = "圖庫不寫死：遇到新圖案會自動學並存檔。要整批更新圖庫，把重建的 tiles.bin 放到\n" +
                (getExternalFilesDir(null)?.path ?: "Android/data/tw.mj.bot/files") + "\n（重新開啟無障礙服務後生效）"
        })
        root.addView(Button(this).apply {
            text = "匯出並分享 log"
            setOnClickListener { b ->
                // v2.6：打包在背景執行緒做（上百張截圖要好幾秒，舊版在主執行緒做，畫面會卡住、可能被判定沒有回應）
                b.isEnabled = false
                Toast.makeText(this@MainActivity, "打包中…", Toast.LENGTH_SHORT).show()
                Thread {
                    val (n, uri) = runCatching { Logger.export(this@MainActivity) }
                        .getOrElse { ("失敗：" + it.message) to null }
                    runOnUiThread {
                        b.isEnabled = true
                        Toast.makeText(this@MainActivity, n, Toast.LENGTH_LONG).show()
                        if (uri != null) {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "application/zip"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            try { startActivity(Intent.createChooser(send, "分享 log")) } catch (_: Throwable) {}
                        }
                    }
                }.start()
            }
        })
        root.addView(Button(this).apply {
            text = "清除 log"
            setOnClickListener {
                Logger.clear()
                Toast.makeText(this@MainActivity, "已清除", Toast.LENGTH_SHORT).show()
            }
        })
        // v2.2：設定項目變多，小螢幕下方的項目會被擋住 → 整頁可以捲動
        setContentView(android.widget.ScrollView(this).apply { isFillViewport = true; addView(root) })
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val cap = CaptureService.instance != null
        val stopped = CaptureService.stoppedAt
        state.text = "MahjongBot v${BuildInfo.VERSION}\n" +
            "螢幕擷取：" + (if (cap) "已開啟（可錄影）" else "未開啟（不錄影，用無障礙截圖）") +
            (if (!cap && stopped > 0) "（${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(stopped))} 被停止）" else "") + "\n" +
            "上次程序結束：" + Diag.lastExitSummary(this) + "\n"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) { Toast.makeText(this, "沒有同意螢幕擷取", Toast.LENGTH_SHORT).show(); return }
        val svc = Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_CODE, resultCode).putExtra(CaptureService.EXTRA_DATA, data)
        startForegroundService(svc)
        state.postDelayed({ refresh() }, 800)
    }
}
