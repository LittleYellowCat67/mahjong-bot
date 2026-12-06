package tw.mj.bot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object Logger {
    private var dir: File? = null
    private const val KEEP_FRAMES = 120
    /** v2.6：廣告截圖（x_*.jpg）最多保留幾張（舊版沒有上限，長時間執行會一直累積） */
    private const val KEEP_X = 150
    /** v2.0：log.txt 超過這個大小就輪替成 log.1.txt（長時間執行時不會無限長大；匯出兩份都會帶上） */
    private const val MAX_LOG = 6L * 1024 * 1024

    fun init(c: Context) {
        if (dir != null) return
        dir = File(c.filesDir, "log").apply { mkdirs() }
        File(dir, "frames").mkdirs()
        Trace.sink = { log(it) }
    }

    /**
     * v2.6：寫檔失敗（儲存空間滿、資料夾被刪）不再丟出例外。這個方法會在主執行緒（無障礙事件）、擷取執行緒、
     * 錄影執行緒被呼叫，那些執行緒上沒接住的例外會讓整個程序結束。
     */
    @Synchronized
    fun log(s: String) {
        val d = dir ?: return
        try {
            val t = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            val f = File(d, "log.txt")
            if (f.length() > MAX_LOG) {
                val old = File(d, "log.1.txt"); old.delete(); f.renameTo(old)
            }
            File(d, "log.txt").appendText("$t $s\n")
        } catch (_: Throwable) {}
    }

    /**
     * v2.6：程式崩潰時用（[Diag]）：不拿 Logger 的鎖直接附加，避免崩潰的執行緒和拿著鎖的執行緒互等、程序卡住不結束。
     * 另外存一份 crash_時間.txt（log 輪替後也找得到）。
     */
    fun logDirect(s: String) {
        val d = dir ?: return
        try {
            val now = Date()
            File(d, "log.txt").appendText(SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(now) + " " + s + "\n")
            File(d, "crash_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now) + ".txt").writeText(s)
            d.listFiles()?.filter { it.name.startsWith("crash_") }?.sortedBy { it.name }?.dropLast(10)?.forEach { it.delete() }
        } catch (_: Throwable) {}
    }

    private fun toBitmap(img: Img): Bitmap = Bitmap.createBitmap(img.px, img.w, img.h, Bitmap.Config.ARGB_8888)

    /** 全域遞增的截圖編號（v2.1）：舊版用每次執行的步數當檔名，第二次執行會覆蓋／被誤刪前一次的圖 */
    private var frameSeq = -1

    /**
     * 每一步的分析畫面（寬 720）。log 的 `截圖=frames/NNNNNN.jpg` 對應它，可用來重播測試。
     * 回傳相對路徑（寫進 log）。保留最新的 [KEEP_FRAMES] 張（依修改時間，不依檔名）。
     */
    /** v2.6：只在取檔名、刪舊檔時拿鎖；壓縮 JPEG（約 50～150 ms）在鎖外做，主執行緒寫 log 不會被擋住。 */
    fun saveFrame(@Suppress("UNUSED_PARAMETER") step: Int, img: Img): String {
        val d = dir ?: return "-"
        val fd = File(d, "frames")
        val name = synchronized(this) {
            if (frameSeq < 0) frameSeq = (fd.listFiles()?.mapNotNull { it.name.removeSuffix(".jpg").toIntOrNull() }?.maxOrNull() ?: 0) + 1
            "%06d.jpg".format(frameSeq++)
        }
        // v2.7：JPEG 壓縮（720×1600 約 50～150 ms）改在背景執行緒做，主迴圈不等它；積了 3 張以上還沒存完就略過這張
        if (pendingSaves.get() >= 3) return "（略過：存圖忙碌）"
        pendingSaves.incrementAndGet()
        saver.execute {
            try { writeFrame(fd, name, img) } finally { pendingSaves.decrementAndGet() }
        }
        return "frames/$name"
    }

    private val pendingSaves = java.util.concurrent.atomic.AtomicInteger(0)
    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frame-saver").apply { priority = Thread.MIN_PRIORITY } }

    private fun writeFrame(fd: File, name: String, img: Img) {
        // v2.6：存圖失敗（空間不足等）只記一筆，不讓這一步失敗（舊版會算成「本輪例外」，連續 5 次就停止 bot）
        try {
            fd.mkdirs()
            val b = toBitmap(img)
            try {
                File(fd, name).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 60, it) }
            } finally { b.recycle() }
            synchronized(this) {
                val all = fd.listFiles()?.filter { !it.name.startsWith("x_") }?.sortedWith(compareBy<File>({ it.lastModified() }, { it.name }))
                if (all != null && all.size > KEEP_FRAMES) all.take(all.size - KEEP_FRAMES).forEach { it.delete() }
            }
        } catch (e: Throwable) {
            log("存截圖失敗：$e")
        }
    }

    /** 廣告等特殊畫面（半解析度，檔名 x_時間_標籤.jpg，不會被一般截圖的保留上限刪掉；v2.6：x_ 檔最多保留 [KEEP_X] 張） */
    fun saveImg(img: Img, tag: String, full: Boolean = false) {
        val d = dir ?: return
        try {
            val fd = File(d, "frames").apply { mkdirs() }
            val b = toBitmap(img)
            // v2.8：full = 原尺寸（重開前的盤面，要看得清牌面才能查辨識錯誤）
            val s = if (full) b else Bitmap.createScaledBitmap(b, img.w / 2, img.h / 2, true)
            val t = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())
            try {
                File(fd, "x_${t}_$tag.jpg").outputStream().use { s.compress(Bitmap.CompressFormat.JPEG, if (full) 88 else 70, it) }
            } finally {
                if (s !== b) s.recycle()
                b.recycle()
            }
            synchronized(this) {
                val xs = fd.listFiles()?.filter { it.name.startsWith("x_") }?.sortedBy { it.name }
                if (xs != null && xs.size > KEEP_X) xs.take(xs.size - KEEP_X).forEach { it.delete() }
            }
        } catch (e: Throwable) { log("存廣告截圖失敗：$e") }
    }

    @Synchronized
    fun clear() {
        val d = dir ?: return
        d.deleteRecursively()
        d.mkdirs()
        File(d, "frames").mkdirs()
        frameSeq = -1
    }

    /** 圖庫縮圖表：內建 36 種 + 這次執行學到的線上種類（N0, N1…；「=」後面是遊戲確認的實際種類）。 */
    private fun libSheet(): Bitmap? {
        val faces = TileBank.sheetFaces()
        if (faces.isEmpty()) return null
        val sc = 4; val cw = Face.W * sc + 8; val ch = Face.H * sc + 34
        val cols = 9; val rows = (faces.size + cols - 1) / cols
        val b = Bitmap.createBitmap(cols * cw, rows * ch, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.DKGRAY)
        val p = Paint().apply { color = Color.WHITE; textSize = 20f; isAntiAlias = true }
        val px = IntArray(Face.W * sc * Face.H * sc)
        for ((k, e) in faces.withIndex()) {
            val (name, v) = e
            for (y in 0 until Face.H * sc) for (x in 0 until Face.W * sc) {
                val o = ((y / sc) * Face.W + x / sc) * 3
                px[y * Face.W * sc + x] = Color.rgb(v[o], v[o + 1], v[o + 2])
            }
            val ox = (k % cols) * cw + 4; val oy = (k / cols) * ch + 2
            b.setPixels(px, 0, Face.W * sc, ox, oy, Face.W * sc, Face.H * sc)
            c.drawText(name, ox.toFloat(), (oy + Face.H * sc + 24).toFloat(), p)
        }
        return b
    }

    /**
     * 打包成 zip 存到「下載」資料夾，回傳 (檔名, uri)。
     * v2.6：不再整段拿著 Logger 的鎖（壓縮上百張圖要好幾秒，期間 bot 和主執行緒寫 log 都會卡住）；
     * 由 App 在背景執行緒呼叫。device.txt 加上實際螢幕尺寸（含系統列）。
     */
    fun export(c: Context): Pair<String, Uri?> {
        val d = dir ?: return "尚未初始化" to null
        try {
            libSheet()?.let { b ->
                try { File(d, "library.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } finally { b.recycle() }
            }
        } catch (e: Throwable) { log("圖庫縮圖表失敗：$e") }
        val dm = c.resources.displayMetrics
        val real = Screen.real(c)
        File(d, "device.txt").writeText(
            "model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n" +
            "android=${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n" +
            "screen=${dm.widthPixels}x${dm.heightPixels} density=${dm.density}\n" +
            "real=${real.first}x${real.second}\n" +
            "app=${BuildInfo.VERSION}\n" +
            "bank=${TileBank.bankClasses} online=${TileBank.onlineClasses}\n" +
            "lastExit=${Diag.lastExitSummary(c)}\n")
        val name = "mahjongbot_log_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return "建立檔案失敗" to null
        c.contentResolver.openOutputStream(uri)?.use { os ->
            ZipOutputStream(os).use { z ->
                d.walkTopDown().filter { it.isFile }.forEach { f ->
                    // 打包中 bot 仍可能刪掉舊截圖：讀不到的檔案略過
                    try {
                        val bytes = f.readBytes()
                        z.putNextEntry(ZipEntry(f.relativeTo(d).path))
                        z.write(bytes)
                        z.closeEntry()
                    } catch (_: java.io.IOException) {}
                }
            }
        }
        return name to uri
    }
}

/** 讓沿用的 JellyBot 程式（AdCloser、Recorder、CaptureService）寫進同一份 log。 */
object BotLog {
    fun add(s: String) = Logger.log(s)
    fun saveFrame(@Suppress("UNUSED_PARAMETER") ctx: Context, img: Img, tag: String, text: String) {
        if (text.isNotEmpty()) Logger.log(text)
        Logger.saveImg(img, tag)
    }
}
