package tw.mj.bot

import android.content.Context
import android.content.SharedPreferences
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * v2.3（使用者 12/05「倍速改成填值 1～100」）：設定頁的「錄影倍速」欄位。
 * 填 1～100 的整數，存在設定鍵 [Recorder.SPEED_KEY]；超出範圍或空白時顯示錯誤、不存。下一段錄影開始時生效。
 */
object SpeedSetting {
    /** 說明文字：影片時間 = 實際時間 ÷ 倍速；每「倍速 × 0.04 秒」取一張截圖（影片約 25 fps） */
    fun note(v: Int): String = "影片時間 = 實際時間 ÷ $v（每 %.2f 秒一張截圖）；下一段錄影開始時生效".format(v * 0.04f)

    /** 輸入值 → 可用的倍速；不能用時回傳 null */
    fun parse(s: String?): Int? = s?.trim()?.toIntOrNull()?.takeIf { it in Recorder.MIN_SPEED..Recorder.MAX_SPEED }

    fun addTo(ctx: Context, root: LinearLayout, p: SharedPreferences) {
        val now = Recorder.clampSpeed(p.getInt(Recorder.SPEED_KEY, Recorder.DEFAULT_SPEED))
        val noteView = TextView(ctx)
        noteView.textSize = 13f
        noteView.text = note(now)
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        val label = TextView(ctx)
        label.text = "錄影倍速（1～100）："
        label.textSize = 15f
        row.addView(label)
        val edit = EditText(ctx)
        edit.inputType = InputType.TYPE_CLASS_NUMBER
        edit.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(3))
        edit.setText(now.toString())
        edit.minEms = 3
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(t: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(e: Editable?) {
                val v = parse(e?.toString())
                if (v == null) { edit.error = "請填 1～100"; return }
                edit.error = null
                p.edit().putInt(Recorder.SPEED_KEY, v).apply()
                noteView.text = note(v)
            }
        })
        row.addView(edit)
        root.addView(row)
        root.addView(noteView)
    }
}
