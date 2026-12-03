package tw.mj.bot

/** 純 Kotlin 程式（辨識、規劃）寫 log 的出口；Android 端接到 Logger，JVM 測試可接到 stdout 或忽略。 */
object Trace {
    @Volatile var sink: (String) -> Unit = {}
    fun log(s: String) = sink(s)
}
