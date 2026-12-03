package tw.mj.bot

import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * 把一份解壓縮後的實機 log（含 log.txt 與 frames/）逐幀重播一次，列出每一步的新判斷與當時的判斷。
 *
 *   ./gradlew :app:testDebugUnitTest --tests '*ReplayLogTest*' -Dreplay=/path/to/mahjongbot_log_xxx
 *
 * 沒有指定 -Dreplay 時不做任何事。用途：每次修改後，拿最新的 log 檢查「當時哪幾步會改變」。
 */
class ReplayLogTest {
    @Test fun replay() {
        val dir = System.getProperty("replay")?.takeIf { it.isNotEmpty() }?.let { File(it) } ?: return
        Fixtures.bank()
        val old = HashMap<String, String>()
        var step: String? = null
        File(dir, "log.txt").takeIf { it.exists() }?.forEachLine { l ->
            Regex("截圖=frames/(\\d+)\\.jpg").find(l)?.let { step = it.groupValues[1]; return@forEachLine }
            if (step != null && l.contains("  → ")) { old[step!!] = l.substringAfter("  → ").take(60); step = null }
        }
        val counts = HashMap<Status, Int>()
        for (f in File(dir, "frames").listFiles()!!.filter { it.name.matches(Regex("\\d+\\.jpg")) }.sortedBy { it.name }) {
            val b = ImageIO.read(f) ?: continue
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            val a = Vision.analyze(img)
            if (a.looksLikeOutOfSpace || (a.tiles.isEmpty() && a.tray.isEmpty())) continue
            val p = Planner.plan(Recognizer.recognize(a), emptyList(), null, 0)
            counts[p.status] = (counts[p.status] ?: 0) + 1
            println("${f.name}  new=[${p.status}] ${p.why.take(50)}   old=${old[f.name.removeSuffix(".jpg")] ?: "-"}")
        }
        println("summary: $counts")
    }
}
