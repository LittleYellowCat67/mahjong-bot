package tw.mj.bot

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v2.6 診斷（作法取自 BlockBlastBot v3.16 的 Diag）。
 *
 * 12/05 23:09 與 23:26 兩次在廣告中整個程序消失、十幾秒後無障礙服務被系統重新連上（log 只看到「圖庫：內建…」），
 * 但 log 裡沒有任何錯誤訊息 —— 舊版沒有攔截「沒接住的例外」，也沒有讀系統記錄的結束原因，所以無法確定是哪一行。
 *  - [installCrashHandler]：任何執行緒沒接住的例外，先把完整錯誤寫進 log.txt 與 crash_時間.txt，再交給系統（程序照樣結束）。
 *  - [logExitReasons]：服務每次連上時，把系統記錄、還沒寫過的「程序結束原因」寫進 log（Android 11 起的 ApplicationExitInfo：
 *    當掉、原生當掉、沒回應 ANR、記憶體不足、被手機管家／使用者關掉…）。第一次執行 v2.6 時也會補記 v2.5 那兩次的原因。
 */
object Diag {
    private const val PREFS = "diag"
    @Volatile private var installed = false

    private fun human(ms: Long) = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    fun installCrashHandler(c: Context) {
        if (installed) return
        installed = true
        val app = c.applicationContext ?: c
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                Logger.logDirect("!!! 程式崩潰（執行緒 ${t.name}）：$sw")
                app.getSharedPreferences(PREFS, 0).edit()
                    .putString("lastCrash", "${human(System.currentTimeMillis())} ${t.name}: ${e.javaClass.simpleName}: ${e.message}")
                    .commit()
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_ANR -> "沒有回應(ANR)"
        ApplicationExitInfo.REASON_CRASH -> "程式崩潰(CRASH)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生程式崩潰(CRASH_NATIVE)"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依賴的程序結束(DEPENDENCY_DIED)"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "資源用量過高(EXCESSIVE_RESOURCE_USAGE)"
        ApplicationExitInfo.REASON_EXIT_SELF -> "自行結束(EXIT_SELF)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失敗"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "記憶體不足被系統關掉(LOW_MEMORY)"
        ApplicationExitInfo.REASON_OTHER -> "其他（常見：手機管家／省電清理）(OTHER)"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "權限變更"
        ApplicationExitInfo.REASON_SIGNALED -> "被系統訊號結束(SIGNALED)"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "使用者強制停止(USER_REQUESTED)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "使用者停止(USER_STOPPED)"
        ApplicationExitInfo.REASON_UNKNOWN -> "不明(UNKNOWN)"
        14 -> "背景凍結(FREEZER)"
        15 -> "套件狀態改變(PACKAGE_STATE_CHANGE)"
        16 -> "App 更新(PACKAGE_UPDATED)"
        else -> "代碼 $r"
    }

    private fun describe(x: ApplicationExitInfo): String =
        "${human(x.timestamp)} ${reasonName(x.reason)}" +
            (x.description?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "") +
            "（重要度 ${x.importance}、PSS ${x.pss / 1024} MB、RSS ${x.rss / 1024} MB、status ${x.status}）"

    /** 服務連上時呼叫：上次寫過之後新增的程序結束原因寫進 log。回傳最近一筆的說明（沒有新的就是 null）。 */
    fun logExitReasons(c: Context): String? {
        return try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val list = am.getHistoricalProcessExitReasons(c.packageName, 0, 8)
            val p = c.getSharedPreferences(PREFS, 0)
            val seen = p.getLong("lastExitTs", 0L)
            var newest = seen
            var last: String? = null
            for (x in list.sortedBy { it.timestamp }) {
                if (x.timestamp <= seen) continue
                newest = maxOf(newest, x.timestamp)
                last = describe(x)
                Logger.log("系統記錄的程序結束：$last")
            }
            if (newest > seen) p.edit().putLong("lastExitTs", newest).apply()
            p.getString("lastCrash", null)?.let { if (last != null) Logger.log("  上次攔到的崩潰：$it") }
            last
        } catch (e: Throwable) {
            Logger.log("讀不到系統的程序結束原因：$e")
            null
        }
    }

    /** App 畫面、device.txt 用：系統記錄的最近一次結束原因 */
    fun lastExitSummary(c: Context): String = try {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getHistoricalProcessExitReasons(c.packageName, 0, 1).firstOrNull()?.let { describe(it) } ?: "（沒有記錄）"
    } catch (e: Throwable) { "（讀不到：${e.javaClass.simpleName}）" }
}

/**
 * v2.6：實際螢幕尺寸（含狀態列、導覽列）。截圖與無障礙節點座標都是這個尺寸；
 * resources.displayMetrics 在 vivo V2446（Android 16）是 720x1457（扣掉系統列），實際是 720x1600。
 */
object Screen {
    fun real(c: Context): Pair<Int, Int> {
        val fallback = c.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        return try {
            val dm = DisplayMetrics()
            val d = c.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") d?.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) dm.widthPixels to dm.heightPixels else fallback
        } catch (_: Throwable) { fallback }
    }
}
