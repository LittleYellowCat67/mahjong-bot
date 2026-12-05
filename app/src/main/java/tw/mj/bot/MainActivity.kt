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
                "2. 要錄影的話，按「開始螢幕擷取」並同意（每次開機或重開 App 都要再按一次）\n" +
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
        root.addView(Button(this).apply {
            // v2.1：學到的新牌（圖庫沒有的圖案）會存檔沿用；學錯時可以清掉重學
            text = "清除學到的新牌（目前 ${TileBank.onlineClasses} 種）"
            setOnClickListener {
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
            setOnClickListener {
                val (n, uri) = runCatching { Logger.export(this@MainActivity) }
                    .getOrElse { ("失敗：" + it.message) to null }
                Toast.makeText(this@MainActivity, n, Toast.LENGTH_LONG).show()
                if (uri != null) {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, "分享 log"))
                }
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
        state.text = "MahjongBot v${BuildInfo.VERSION}\n" +
            "螢幕擷取：" + (if (CaptureService.instance != null) "已開啟（可錄影）" else "未開啟（不錄影，用無障礙截圖）") + "\n"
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
