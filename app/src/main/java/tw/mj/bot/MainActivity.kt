package tw.mj.bot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        root.addView(TextView(this).apply {
            textSize = 16f
            text = "1. 到無障礙設定開啟 MahjongBot\n" +
                "2. 進入 Vita 麻將關卡\n" +
                "3. 按右上角的 ▶ 開始、■ 停止\n" +
                "4. 有問題就按「匯出並分享 log」（也會存一份在「下載」）\n"
        })
        root.addView(Button(this).apply {
            text = "開啟無障礙設定"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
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
}
