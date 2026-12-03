package tw.mj.bot

/** ARGB 像素（沿用 JellyBot）。純 Kotlin：辨識與規劃都只依賴它，可在 JVM 測試中直接用截圖建立。 */
class Img(val w: Int, val h: Int, val px: IntArray) {
    fun c(x: Int, y: Int): Int = px[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]

    /** 等比例縮放到寬 [tw]（區域平均）；寬度已相同時直接回傳自己，不複製。 */
    fun scaledToWidth(tw: Int): Img {
        if (w == tw) return this
        val th = (h.toLong() * tw / w).toInt()
        val out = IntArray(tw * th)
        for (y in 0 until th) {
            val sy0 = y * h / th; val sy1 = maxOf(sy0 + 1, (y + 1) * h / th)
            for (x in 0 until tw) {
                val sx0 = x * w / tw; val sx1 = maxOf(sx0 + 1, (x + 1) * w / tw)
                var r = 0; var g = 0; var b = 0; var n = 0
                for (yy in sy0 until sy1) for (xx in sx0 until sx1) {
                    val c = px[yy * w + xx]
                    r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255; n++
                }
                out[y * tw + x] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return Img(tw, th, out)
    }
}
