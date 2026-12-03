package tw.mj.bot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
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

    fun init(c: Context) {
        if (dir != null) return
        dir = File(c.filesDir, "log").apply { mkdirs() }
        File(dir, "frames").mkdirs()
    }

    @Synchronized
    fun log(s: String) {
        val d = dir ?: return
        val t = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        File(d, "log.txt").appendText("$t $s\n")
    }

    @Synchronized
    fun saveFrame(step: Int, b: Bitmap) {
        val d = dir ?: return
        val fd = File(d, "frames")
        File(fd, "%05d.jpg".format(step)).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 60, it) }
        b.recycle()
        val all = fd.listFiles()?.filter { !it.name.startsWith("x_") }?.sortedBy { it.name } ?: return
        if (all.size > KEEP_FRAMES) all.take(all.size - KEEP_FRAMES).forEach { it.delete() }
    }

    /** 廣告等特殊畫面（半解析度，檔名 x_時間_標籤.jpg，不會被一般截圖的保留上限刪掉，每段廣告最多 6 張） */
    @Synchronized
    fun saveImg(img: Img, tag: String) {
        val d = dir ?: return
        val b = Bitmap.createBitmap(img.px, img.w, img.h, Bitmap.Config.ARGB_8888)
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

    /** 打包成 zip 存到「下載」資料夾，回傳 (檔名, uri)。 */
    @Synchronized
    fun export(c: Context): Pair<String, Uri?> {
        val d = dir ?: return "尚未初始化" to null
        // 圖庫縮圖表 + 裝置資訊
        Planner.libSheet()?.let { b ->
            File(d, "library.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            b.recycle()
        }
        val dm = c.resources.displayMetrics
        File(d, "device.txt").writeText(
            "model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n" +
            "android=${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n" +
            "screen=${dm.widthPixels}x${dm.heightPixels} density=${dm.density}\n" +
            "library=${Planner.libSize}\n")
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
