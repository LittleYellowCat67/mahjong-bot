package tw.mj.bot

import org.junit.Test
import java.io.File
import java.io.FileInputStream
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * v2.2「有沒有該消沒有消」稽核工具：用目前的偵測／辨識／規劃重播實機 log。
 *
 *   ./gradlew :app:testDebugUnitTest --tests '*LogAuditTool*' -DauditLogs=/path/to/logs -i
 *
 * `auditLogs` 底下每個資料夾是一份解壓後的 log（log.txt + frames/）。只用 log 裡還留著截圖的步驟；
 * 同一個截圖檔名在 log 裡出現多次時（舊版每次嘗試從頭編號），只用最後一次（檔案是最後一次寫的）。
 *
 * 輸出：
 *  1. 當時 bot 的決定 vs 現在的規劃（例如「當時判死局 → 現在找得到配托盤」）。
 *  2. 當時「點了而且成功」的牌，現在的規則是否仍判為可點（被判成被壓住／被夾住 = 規則錯，必須是 0）。
 *  3. IQ 加分牌：偵測到幾張、可點的有幾張辨識確定。
 *  4. v2.3：當時「點了沒反應」的牌，現在有幾張判成不可點；邊線偵測與格點掃描各找到幾張。
 */
class LogAuditTool {
    private class Step(val frame: File, val action: String, val tapL: Int, val tapT: Int, val ok: Boolean?)

    private fun parse(dir: File): List<Step> {
        val log = File(dir, "log.txt"); if (!log.isFile) return emptyList()
        val shot = Regex("""#\d+ 牌=.*截圖=(frames/\S+\.jpg)""")
        val act = Regex("""→ \[(\w+)]""")
        val legacy = listOf("配托盤" to "MATCH", "盤面成對" to "PAIR", "放入托盤" to "PLACE", "放單牌" to "PLACE", "沒有不會塞滿托盤的步" to "NO_SAFE_MOVE")
        val tap = Regex("""點\((\d+),(\d+)\)""")
        val last = LinkedHashMap<String, Step?>()
        var frame: String? = null; var action: String? = null; var l = -1; var t = -1
        for (line in log.readLines()) {
            shot.find(line)?.let { frame = it.groupValues[1]; action = null; l = -1; t = -1; last[frame!!] = null; return@let }
            val f = frame ?: continue
            if (action == null && line.contains("→ ")) {
                action = act.find(line)?.groupValues?.get(1) ?: legacy.firstOrNull { line.contains("→ " + it.first) || line.contains("必下：" + it.first) }?.second
                tap.find(line)?.let { l = it.groupValues[1].toInt(); t = it.groupValues[2].toInt() }
                if (action != null) last[f] = Step(File(dir, f), action!!, l, t, null)
            } else if (action != null && line.contains("結果：")) {
                last[f] = Step(File(dir, f), action!!, l, t, line.contains("結果：成功"))
                action = "done"
            }
        }
        return last.values.filterNotNull().filter { it.frame.isFile && it.action != "done" }
    }

    @Test fun audit() {
        val root = System.getProperty("auditLogs")?.let { File(it) } ?: return
        FileInputStream(File("src/main/assets/tiles.bin")).use { TileBank.load(it) }
        val trans = HashMap<String, Int>()
        var steps = 0; var taps = 0; var tapCovered = 0; var tapSide = 0; var tapMissing = 0
        var fails = 0; var failNowBlocked = 0; var seeds = 0; var inferred = 0
        var badges = 0; var badgeFree = 0; var badgeSure = 0
        val examples = ArrayList<String>()
        for (dir in root.listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }) {
            for (s in parse(dir)) {
                val bi = ImageIO.read(s.frame) ?: continue
                var img = Img(bi.width, bi.height, bi.getRGB(0, 0, bi.width, bi.height, null, 0, bi.width))
                if (img.w != Vision.W) img = img.scaledToWidth(Vision.W)
                TileBank.resetOnline(); Recognizer.reset()
                val a = Vision.analyze(img)
                val rf = Recognizer.recognize(a)
                steps++
                seeds += a.seeds; inferred += a.tiles.size - a.seeds
                for ((i, t) in a.tiles.withIndex()) if (t.badge) { badges++; if (t.free) { badgeFree++; if (rf.rec[i]?.sure == true) badgeSure++ } }
                val p = Planner.plan(rf, emptyList(), null, Planner.RECHECKS_BEFORE_PROBE + 2)
                val key = "${s.action} → ${p.status}"
                trans[key] = (trans[key] ?: 0) + 1
                if (s.action != "MATCH" && p.status == Status.MATCH && examples.size < 30)
                    examples.add("  ${dir.name}/${s.frame.name}：當時 ${s.action}，現在 ${p.why}")
                if (s.ok == false && s.tapL >= 0) {
                    // v2.3：點了沒反應（托盤張數沒變）的牌，現在是否判成不可點
                    fails++
                    val t = a.tiles.firstOrNull { abs(it.l - s.tapL) <= 8 && abs(it.t - s.tapT) <= 8 }
                    if (t != null && !t.free) failNowBlocked++
                    else examples.add("  ?? ${dir.name}/${s.frame.name}：點了沒反應的 (${s.tapL},${s.tapT}) 現在仍判成可點")
                }
                if (s.ok == true && s.tapL >= 0) {
                    taps++
                    val t = a.tiles.firstOrNull { abs(it.l - s.tapL) <= 8 && abs(it.t - s.tapT) <= 8 }
                    when {
                        t == null -> tapMissing++
                        t.covered -> { tapCovered++; examples.add("  !! ${dir.name}/${s.frame.name}：點了成功的 (${s.tapL},${s.tapT}) 現在判成被壓住") }
                        t.sideLocked -> { tapSide++; examples.add("  !! ${dir.name}/${s.frame.name}：點了成功的 (${s.tapL},${s.tapT}) 現在判成被夾住") }
                    }
                }
            }
        }
        println("重播 $steps 個決策畫面（當時的決定 → 現在的規劃）：")
        for ((k, v) in trans.entries.sortedByDescending { it.value }) println("  $v  $k")
        println("當時點了而且成功的牌 $taps 張：現在判成被壓住 $tapCovered、被夾住 $tapSide、偵測不到 $tapMissing（被壓住／被夾住必須是 0）")
        println("當時點了沒反應的牌 $fails 張：現在判成不可點 $failNowBlocked 張")
        println("偵測：邊線找到 $seeds 張、格點掃描補上 $inferred 張（平均每幀 %.1f + %.1f）".format(seeds / maxOf(1, steps).toFloat(), inferred / maxOf(1, steps).toFloat()))
        println("IQ 加分牌：偵測到 $badges 張，可點 $badgeFree 張，其中辨識確定 $badgeSure 張")
        examples.forEach { println(it) }
    }
}
