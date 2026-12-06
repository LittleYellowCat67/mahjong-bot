package tw.mj.bot

/** v2.7：縮時錄影的數字（純 Kotlin，有單元測試）。 */
object RecMath {
    /**
     * 位元率：每張截圖的預算（全解析度約 150 KB、一半約 50 KB）× 實際時間每秒張數（25 / 倍速），範圍 0.2～12 Mbit/s。
     * 5 倍 = 6 Mbit/s（實際時間）→ 縮時後約 30 Mbps；一半解析度時和 v2.6 相同（5 倍 = 2 Mbit/s）。
     */
    fun bitrate(speedup: Int, pixels: Int): Int {
        val perFrameBytes = if (pixels >= 600_000) 150_000L else 50_000L
        return (perFrameBytes * 8 * 25 / speedup.coerceIn(1, 100)).coerceIn(200_000L, 12_000_000L).toInt()
    }
}
