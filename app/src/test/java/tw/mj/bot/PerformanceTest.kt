package tw.mj.bot

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 每一步的計算時間（JVM；手機約慢 3~8 倍）。規劃器以記憶化搜尋，應遠低於 v1.x 的 100~330 ms。 */
class PerformanceTest {
    @Test fun perStepTiming() {
        Fixtures.bank()
        val names = File("src/test/resources/frames").listFiles()!!.map { it.name.removeSuffix(".jpg") }.sorted()
        repeat(2) { for (n in names) Fixtures.run(n) }      // JIT 暖身
        var worstPlan = 0L; var sumV = 0L; var sumR = 0L; var sumP = 0L
        for (n in names) {
            Recognizer.reset()
            val img = Fixtures.img(n)
            val t0 = System.nanoTime(); val a = Vision.analyze(img)
            val t1 = System.nanoTime(); val rf = Recognizer.recognize(a)
            val t2 = System.nanoTime(); Planner.plan(rf, emptyList(), null, 0)
            val t3 = System.nanoTime()
            sumV += t1 - t0; sumR += t2 - t1; sumP += t3 - t2; worstPlan = maxOf(worstPlan, t3 - t2)
        }
        val k = names.size * 1_000_000.0
        println("frames=${names.size} vision=%.1fms recognize(cold cache)=%.1fms plan=%.2fms worstPlan=%.1fms".format(sumV / k, sumR / k, sumP / k, worstPlan / 1e6))
        assertTrue(worstPlan / 1e6 < 300)
    }
}
