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
    private const val KEEP_FRAMES = 60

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
        val all = fd.listFiles()?.sortedBy { it.name } ?: return
        if (all.size > KEEP_FRAMES) all.take(all.size - KEEP_FRAMES).forEach { it.delete() }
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
