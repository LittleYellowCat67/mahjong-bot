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
    /** v2.0：log.txt 超過這個大小就輪替成 log.1.txt（長時間執行時不會無限長大；匯出兩份都會帶上） */
    private const val MAX_LOG = 6L * 1024 * 1024

    fun init(c: Context) {
        if (dir != null) return
        dir = File(c.filesDir, "log").apply { mkdirs() }
        File(dir, "frames").mkdirs()
        Trace.sink = { log(it) }
    }

    @Synchronized
    fun log(s: String) {
        val d = dir ?: return
        val t = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val f = File(d, "log.txt")
        if (f.length() > MAX_LOG) {
            val old = File(d, "log.1.txt"); old.delete(); f.renameTo(old)
        }
        File(d, "log.txt").appendText("$t $s\n")
    }

    private fun toBitmap(img: Img): Bitmap = Bitmap.createBitmap(img.px, img.w, img.h, Bitmap.Config.ARGB_8888)

    /** 每一步的分析畫面（寬 720）。檔名 = 步數，log 的 `截圖=frames/NNNNN.jpg` 對應它，可用來重播測試。 */
    @Synchronized
    fun saveFrame(step: Int, img: Img) {
        val d = dir ?: return
        val fd = File(d, "frames")
        val b = toBitmap(img)
        try {
            File(fd, "%05d.jpg".format(step)).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 60, it) }
        } finally { b.recycle() }
        val all = fd.listFiles()?.filter { !it.name.startsWith("x_") }?.sortedBy { it.name } ?: return
        if (all.size > KEEP_FRAMES) all.take(all.size - KEEP_FRAMES).forEach { it.delete() }
    }

    /** 廣告等特殊畫面（半解析度，檔名 x_時間_標籤.jpg，不會被一般截圖的保留上限刪掉，每段廣告最多 6 張） */
    @Synchronized
    fun saveImg(img: Img, tag: String) {
        val d = dir ?: return
        val b = toBitmap(img)
        val s = Bitmap.createScaledBitmap(b, img.w / 2, img.h / 2, true)
        val t = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())
        File(d, "frames/x_${t}_$tag.jpg").outputStream().use { s.compress(Bitmap.CompressFormat.JPEG, 70, it) }
        if (s !== b) s.recycle()
        b.recycle()
    }

    @Synchronized
    fun clear() {
        val d = dir ?: return
        d.deleteRecursively()
        d.mkdirs()
        File(d, "frames").mkdirs()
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

    /** 打包成 zip 存到「下載」資料夾，回傳 (檔名, uri)。 */
    @Synchronized
    fun export(c: Context): Pair<String, Uri?> {
        val d = dir ?: return "尚未初始化" to null
        libSheet()?.let { b ->
            File(d, "library.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            b.recycle()
        }
        val dm = c.resources.displayMetrics
        File(d, "device.txt").writeText(
            "model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n" +
            "android=${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n" +
            "screen=${dm.widthPixels}x${dm.heightPixels} density=${dm.density}\n" +
            "app=${BuildInfo.VERSION}\n" +
            "bank=${TileBank.bankClasses} online=${TileBank.onlineClasses}\n")
        val name = "mahjongbot_log_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }
        val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return "建立檔案失敗" to null
        c.contentResolver.openOutputStream(uri)?.use { os ->
            ZipOutputStream(os).use { z ->
                d.walkTopDown().filter { it.isFile }.forEach { f ->
                    z.putNextEntry(ZipEntry(f.relativeTo(d).path))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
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
