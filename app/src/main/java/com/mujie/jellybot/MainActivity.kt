package com.mujie.jellybot

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val REQ_CAP = 7

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); BotLog.init(this)
        val d = resources.displayMetrics.density
        val p = getSharedPreferences("cfg", 0)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * d).toInt(), (28 * d).toInt(), (20 * d).toInt(), (20 * d).toInt()) }
        fun text(s: String, size: Float = 14f, bold: Boolean = false) = TextView(this).apply {
            text = s; textSize = size; setTextColor(Color.rgb(30, 30, 40)); if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt()); col.addView(this)
        }
        fun button(s: String, f: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; setOnClickListener { f() }; col.addView(this) }
        fun number(label: String, key: String, def: Int) {
            text(label, 13f)
            col.addView(EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(p.getInt(key, def).toString())
                setOnFocusChangeListener { _, has -> if (!has) text.toString().toIntOrNull()?.let { p.edit().putInt(key, it).apply() } }
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun afterTextChanged(e: android.text.Editable?) { e.toString().toIntOrNull()?.let { p.edit().putInt(key, it).apply() } }
                    override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                    override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                })
            })
        }

        text("JellyBot — Jelly Busters 自動遊玩", 20f, true)
        text("1. 開啟無障礙服務「JellyBot 自動點擊」（更新 App 後請確認它還開著）\n2. 按「開始螢幕擷取」並選「整個畫面」\n3. 進入遊戲，點浮動鈕 ▶ 開始、⏸ 暫停；📤 打包記錄並分享（浮動鈕可拖曳移動，位置會記住）\n\n" +
            "控制列 5 秒沒碰就自動縮成一個小圓點：第一次點圓點只會叫出控制列，第二次點才會操作按鈕。圓點顏色：綠＝執行中、藍＝觀察中、灰＝暫停、紅＝需要你處理。\n" +
            "右上角固定顯示「剩 N」＝這關還要消的方塊數（只在關卡畫面出現）。\n\n遇到失敗畫面、廣告或卡住會自動處理或暫停，不會花金幣復活、不用道具。", 14f)
        button("1. 開啟無障礙設定") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("2. 開始螢幕擷取") { requestCapture() }
        button("停止螢幕擷取") { BotService.instance?.stop("已停止"); stopService(Intent(this, CaptureService::class.java)); refresh() }
        button("📤 打包分享記錄給 Claude（zip）") { exportLog() }
        text("進階設定", 16f, true)
        number("一圈的時間估計 (ms)：同時在輸送帶上的果凍會用這個判斷是否還在跑", "lapMs", 9000)
        number("每次點擊後等待 (ms)", "settleMs", 350)
        number("垂直偏移 (px)：如果點擊位置整體偏上/偏下才調整", "yOff", 0)
        col.addView(android.widget.CheckBox(this).apply {
            text = "真正死局時自動退出重玩（會扣一條命，但死局本來就會輸、一樣扣命；只在完全沒有安全步時才觸發）"
            isChecked = p.getBoolean("autoRestart3", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("autoRestart3", c).apply() }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "無限重開（v2.17）：輸了或死局就一直重開，不會因次數停下（取消勾選才用下面的上限）"
            isChecked = p.getBoolean("restartForever", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("restartForever", c).apply() }
        })
        number("每關最多自動重開次數（只有取消「無限重開」才有用，最多 20）", "maxRestarts", 10)
        number("沒命時每隔幾分鐘回主畫面看命恢復了沒（v2.17，預設 20）", "livesCheckMin", 20)
        col.addView(android.widget.CheckBox(this).apply {
            text = "輸送帶停車：輸送帶上的果凍不佔 holder，回來就立刻再派出去，最多同時 8 隻在場（holder 保持 ≤3 格）"
            isChecked = p.getBoolean("beltParking", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("beltParking", c).apply() }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "時間軸否決（v2.16）：模擬整條輸送帶，拉這隻牌堆果凍會讓 holder 爆掉（不拉不會爆）就先不拉"
            isChecked = p.getBoolean("tsimVeto", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("tsimVeto", c).apply() }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "快速連點（v2.09）：holder 快滿、又有果凍要回來時，對最新回來的那隻每 0.1 秒點一次，直到它出去"
            isChecked = p.getBoolean("spamResend", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("spamResend", c).apply() }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "暫停思考：輸過的關卡，輸送帶在跑時開夾子畫面讓遊戲暫停，想清楚再出手（同時更新牌堆記憶）"
            isChecked = p.getBoolean("thinkPause", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("thinkPause", c).apply() }
        })
        // ---- v2.32 timelapse (replaces the continuous in-level recording)
        text("縮時攝影（v2.32，取代原本的連續錄影）", 16f, true)
        val lapseInfo = TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(40, 70, 120)); setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt()) }
        fun lapseNow() = LapseSettings.sane(LapseSettings(
            enabled = p.getBoolean("lapse", true),
            intervalMs = (p.getFloat("lapseIntervalS", LapseSettings.INTERVAL_DEF_S.toFloat()) * 1000).toLong(),
            fps = p.getInt("lapseFps", LapseSettings.FPS_DEF),
            speed = p.getFloat("lapseSpeed", LapseSettings.SPEED_DEF.toFloat()).toDouble(),
            keepLost = p.getBoolean("lapseKeepLost", false)))
        fun refreshLapse() { val s = lapseNow(); lapseInfo.text = if (s.enabled) LapseInput.describe(s) else "（縮時攝影已關閉）" }
        col.addView(android.widget.CheckBox(this).apply {
            text = "關卡內縮時攝影：只拍遊戲畫面（Android 14 以上直接截遊戲視窗，不含控制列與右上角計數器），每次嘗試一支影片，存到 影片/JellyBot；畫面上會加大字的關卡、剩餘方塊和結果"
            isChecked = p.getBoolean("lapse", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("lapse", c).apply(); refreshLapse() }
        })
        decimal("① 截圖間隔（秒）：多久截一張遊戲畫面（實際時間）。0.5–30，預設 1", p.getFloat("lapseIntervalS", 1f).toDouble(),
            LapseSettings.INTERVAL_MIN_S, LapseSettings.INTERVAL_MAX_S, "截圖間隔", "秒", false, col, d) { v -> p.edit().putFloat("lapseIntervalS", v.toFloat()).apply(); refreshLapse() }
        decimal("② 影片 FPS：成品每秒幾格，只影響流暢度、不影響速度。10–60，預設 30", p.getInt("lapseFps", 30).toDouble(),
            LapseSettings.FPS_MIN.toDouble(), LapseSettings.FPS_MAX.toDouble(), "影片 FPS", "", true, col, d) { v -> p.edit().putInt("lapseFps", v.toInt()).apply(); refreshLapse() }
        decimal("③ 播放速度（倍）：影片比實際快幾倍，例如 60 ＝ 實際 1 分鐘變成影片 1 秒。2–600，預設 30", p.getFloat("lapseSpeed", 30f).toDouble(),
            LapseSettings.SPEED_MIN, LapseSettings.SPEED_MAX, "播放速度", "倍", false, col, d) { v -> p.edit().putFloat("lapseSpeed", v.toFloat()).apply(); refreshLapse() }
        col.addView(android.widget.CheckBox(this).apply {
            text = "失敗的那次也保留縮時影片（預設不保留，和以前錄影的規則一樣：過關、停止的才存）"
            isChecked = p.getBoolean("lapseKeepLost", false)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("lapseKeepLost", c).apply(); refreshLapse() }
        })
        col.addView(lapseInfo); refreshLapse()
        text("記錄（Log）", 16f, true)
        col.addView(android.widget.CheckBox(this).apply {
            text = "精簡 Log：檔案只寫 INFO / WARN / ERROR（盤面、搜尋細節等 DEBUG 只留在 log.txt 和事件快照裡），檔案約小 5 倍。預設關閉＝完整記錄"
            isChecked = p.getBoolean("logCompact", false)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("logCompact", c).apply(); BotLog.compact = c }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "開局用夾子（Claw）偷看整副牌堆再關掉（只在顯示 FREE 或有次數時；請先確認關掉不會消耗）"
            isChecked = p.getBoolean("peekClaw", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("peekClaw", c).apply() }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "自動關廣告：只點畫面上下邊緣的 X／Close／Skip，不碰安裝、下載、購買；跳到 Play 商店或瀏覽器就按返回（v1.63）"
            isChecked = p.getBoolean("adClose", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("adClose", c).apply() }
        })
        col.addView(android.widget.CheckBox(this).apply {
            text = "Out of Space 時按黃色 Play On ▶ 看廣告復活（不花金幣；綠色金幣按鈕和 Fail Offer 永遠不按）"
            isChecked = p.getBoolean("adRevive", true)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean("adRevive", c).apply() }
        })
        number("每次嘗試最多看廣告復活次數", "maxAdRevives", 5)
        // v2.32 (bug since v1.62): the level memory lives in "levelmem2"; this button only cleared the old "levelmem"
        button("清除已記住的關卡牌堆與輸局步法") {
            val n = getSharedPreferences("levelmem2", 0).all.size
            getSharedPreferences("levelmem2", 0).edit().clear().apply(); getSharedPreferences("levelmem", 0).edit().clear().apply()
            BotLog.add("level memory cleared by the user ($n stored levels)")
            Toast.makeText(this, "已清除 $n 關的記憶", Toast.LENGTH_SHORT).show()
        }
        button("顯示／重設跨關經驗") {
            val l = Lessons(this)
            android.app.AlertDialog.Builder(this).setTitle("跨關經驗").setMessage("目前：" + l.summary() +
                "\n\ndead = 擋路果凍的懲罰（輸越多越怕卡格子）\nlive = 佔格子的懲罰\nspare = 是否保留一格空位")
                .setPositiveButton("保留", null)
                .setNegativeButton("重設") { _, _ -> l.reset(); Toast.makeText(this, "已重設", Toast.LENGTH_SHORT).show() }.show()
        }
        status = text("", 13f)

        setContentView(ScrollView(this).apply { addView(col, ViewGroup.LayoutParams(-1, -2)) })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    /**
     * v2.32: a number field with a range check. Typing a valid number saves it at once; out of range -> the nearest allowed
     * value is saved and the message says so; not a number -> nothing changes and the message says that. When the field
     * loses focus it shows the value that is really in use.
     */
    private fun decimal(label: String, current: Double, min: Double, max: Double, what: String, unit: String, integer: Boolean,
                        col: LinearLayout, d: Float, save: (Double) -> Unit) {
        col.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(Color.rgb(30, 30, 40)); setPadding(0, (6 * d).toInt(), 0, 0) })
        val msg = TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(200, 80, 0)); visibility = android.view.View.GONE }
        var inUse = current.coerceIn(min, max)
        fun show(v: Double) = if (integer) v.toInt().toString() else LapseInput.fmt(v)
        val et = EditText(this).apply {
            inputType = if (integer) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(show(inUse))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(e: android.text.Editable?) {
                    val r = LapseInput.check(e.toString(), min, max, what, unit)
                    val v = r.value?.let { if (integer) Math.round(it).toDouble() else it }
                    if (v != null) { inUse = v; save(v) }
                    msg.text = r.message; msg.visibility = if (r.message.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
                }
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            })
            setOnFocusChangeListener { _, has -> if (!has && text.toString() != show(inUse)) { setText(show(inUse)); msg.text = "$what 使用 ${show(inUse)}$unit"; msg.visibility = android.view.View.VISIBLE } }
        }
        col.addView(et); col.addView(msg)
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val a11y = BotService.instance != null
        val cap = CaptureService.instance != null
        status.text = "無障礙服務：${if (a11y) "✅" else "❌"}\n螢幕擷取：${if (cap) "✅" else "❌"}"
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION") startActivityForResult(i, REQ_CAP)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAP) return
        if (resultCode != RESULT_OK || data == null) { Toast.makeText(this, "未授權螢幕擷取", Toast.LENGTH_SHORT).show(); return }
        val svc = Intent(this, CaptureService::class.java).putExtra(CaptureService.EXTRA_CODE, resultCode).putExtra(CaptureService.EXTRA_DATA, data)
        startForegroundService(svc)
        status.postDelayed({ refresh() }, 600)
        Toast.makeText(this, "擷取已開始，切到遊戲按浮動鈕 ▶", Toast.LENGTH_LONG).show()
    }

    private fun exportLog() {
        Thread {
            try {
                val f = BotLog.export(this, CaptureService.instance?.grab())
                runOnUiThread {
                    Toast.makeText(this, "已存到「下載」：${f.name}", Toast.LENGTH_LONG).show()
                    BotLog.share(this, f)
                }
            } catch (e: Throwable) { runOnUiThread { Toast.makeText(this, "匯出失敗：$e", Toast.LENGTH_LONG).show() } }
        }.start()
    }
}
