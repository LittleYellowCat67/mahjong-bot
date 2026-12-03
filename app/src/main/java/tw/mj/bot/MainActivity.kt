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
            text = "錄影（只錄關卡；過關和手動停止保留，輸掉的那局刪除；存到 影片/Movies/MahjongBot）"
            isChecked = p.getBoolean("record", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("record", c).apply() }
        })
        root.addView(CheckBox(this).apply {
            text = "自動關廣告（只按關閉／Skip／角落 ✕，不點安裝、商店）"
            isChecked = p.getBoolean("adClose", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("adClose", c).apply() }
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
        setContentView(root)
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
