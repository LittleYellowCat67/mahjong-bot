package tw.mj.bot

/** ARGB 像素（沿用 JellyBot）。 */
class Img(val w: Int, val h: Int, val px: IntArray) {
    fun c(x: Int, y: Int): Int = px[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
}

/** 讓沿用的 JellyBot 程式（AdCloser、Recorder、CaptureService）寫進同一份 log。 */
object BotLog {
    fun add(s: String) = Logger.log(s)
    fun saveFrame(@Suppress("UNUSED_PARAMETER") ctx: android.content.Context, img: Img, tag: String, text: String) {
        if (text.isNotEmpty()) Logger.log(text)
        Logger.saveImg(img, tag)
    }
}
