package tw.mj.bot

import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * v2.5：由一份實機 log 的連續截圖（同一關的幾次嘗試）合併出模擬器版面（tools/sim_world_*.txt）。
 *
 *   -DbuildWorld=/path/to/mahjongbot_log_x -DworldSteps=103-190 -DworldStarts=103,122,143,164,183 -DworldOut=../tools/sim_world_lv6.txt
 *
 * 位置與「拿掉哪張才露出」用版面記憶（[LayoutMemory]）的對應；「壓住它的牌」用 Vision 的 coverers；
 * 左右相鄰用 Vision 的立體格點鄰居（同一層），存成第 8、9 欄 L:… R:…（模擬器有這兩欄時不再用像素距離猜鄰居）。
 */
class WorldBuildTool {
    @Test fun build() {
        val dir = System.getProperty("buildWorld")?.let { File(it) } ?: return
        val (from, to) = System.getProperty("worldSteps")!!.split('-').map { it.toInt() }
        val starts = System.getProperty("worldStarts")!!.split(',').map { it.toInt() }.toSet()
        val out = File(System.getProperty("worldOut") ?: "../tools/sim_world_new.txt")
        Fixtures.bank()
        val taps = HashMap<Int, IntArray>(); val ok = HashMap<Int, Boolean>()
        var cur = -1
        File(dir, "log.txt").forEachLine { l ->
            Regex("#(\\d+) 牌=").find(l)?.let { cur = it.groupValues[1].toInt() }
            Regex("→ \\[[A-Z_]+\\].* 點\\((\\d+),(\\d+)\\)").find(l)?.let { if (cur > 0) taps[cur] = intArrayOf(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
            if (l.contains("結果：成功") || l.contains("遊戲確認同種") || l.contains("意外配對")) ok[cur] = true
            if (l.contains("上一張沒反應")) ok[cur] = false
        }
        val mem = LayoutMemory()
        val sideL = HashMap<Int, HashMap<Int, Int>>(); val sideR = HashMap<Int, HashMap<Int, Int>>(); val covBy = HashMap<Int, HashMap<Int, Int>>()
        val seen = HashMap<Int, Int>()
        fun bump(m: HashMap<Int, HashMap<Int, Int>>, e: Int, o: Int) { val x = m.getOrPut(e) { HashMap() }; x[o] = (x[o] ?: 0) + 1 }
        val open0 = HashSet<Int>()
        var prev: Analysis? = null; var prevStep = -1
        var units = ArrayList<Float>()
        for (s in from..to) {
            val f = File(dir, "frames/%06d.jpg".format(s)); if (!f.exists()) continue
            val b = ImageIO.read(f) ?: continue
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            val a = Vision.analyze(img)
            if (a.tiles.isEmpty() || a.looksLikeOutOfSpace) continue
            units.add(a.unit)
            if (s in starts) println("$s: " + mem.startAttempt(a)) else {
                val tp = taps[prevStep]
                val tapped = if (tp != null && prev != null) prev.tiles.firstOrNull { abs(it.l - tp[0]) <= 4 && abs(it.t - tp[1]) <= 4 } else null
                mem.observe(a, tapped, tapped != null && ok[prevStep] == true)
            }
            val ids = mem.lastIds
            for ((i, t) in a.tiles.withIndex()) {
                val e = ids[i]
                seen[e] = (seen[e] ?: 0) + 1
                t.nbrL?.forEach { j -> bump(sideL, e, ids[j]) }
                t.nbrR?.forEach { j -> bump(sideR, e, ids[j]) }
                t.coverers.forEach { j -> if (j < ids.size) bump(covBy, e, ids[j]) }
                if (s in starts) open0.add(e)
            }
            prev = a; prevStep = s
        }
        units.sort()
        val u = units[units.size / 2]
        // 清理：只出現 1 幀的位置是偵測雜訊；壓住／鄰居關係至少看過 2 次；
        // 「拿掉才露出」只給開局看不到的位置，而且擋住它的牌必須和它重疊一半以上（版面記憶把同時出現的雜訊也記成被擋住）
        val keep0 = mem.entries.indices.filter { (seen[it] ?: 0) >= 2 }
        fun overlap0(a: LayoutMemory.Entry, b: LayoutMemory.Entry): Float {
            val w = minOf(a.r, b.r) - maxOf(a.l, b.l); val h = minOf(a.b, b.b) - maxOf(a.t, b.t)
            return if (w <= 0 || h <= 0) 0f else w.toFloat() * h / ((a.r - a.l).toFloat() * (a.b - a.t))
        }
        // 開局看不到、又找不到壓住／擋住它的牌（重疊一半以上）的位置：無法在模擬裡決定何時露出 → 不收
        val keep = keep0.filter { e -> e in open0 || (covBy[e] ?: HashMap()).any { it.value >= 2 && it.key in keep0 } ||
            mem.entries[e].above.any { it in keep0 && overlap0(mem.entries[e], mem.entries[it]) >= 0.5f } }
        val idx = HashMap<Int, Int>(); keep.forEachIndexed { k, e -> idx[e] = k }
        fun overlap(a: LayoutMemory.Entry, b: LayoutMemory.Entry): Float {
            val w = minOf(a.r, b.r) - maxOf(a.l, b.l); val h = minOf(a.b, b.b) - maxOf(a.t, b.t)
            return if (w <= 0 || h <= 0) 0f else w.toFloat() * h / ((a.r - a.l).toFloat() * (a.b - a.t))
        }
        fun rel(m: HashMap<Int, HashMap<Int, Int>>, e: Int) = (m[e] ?: HashMap()).filter { it.value >= 2 && it.key in idx }.keys
        val sb = StringBuilder()
        sb.append("# 模擬器世界：${dir.name} 第 $from~$to 步（${starts.size} 次嘗試）合併的版面（v2.5 WorldBuildTool 產生）\n")
        sb.append("# 每行：l t r b 壓住它的牌 擋住它的牌(拿掉後才露出) 開局可見 L:同層左鄰 R:同層右鄰；牌種在模擬時隨機成對洗牌\n")
        sb.append("W G0 ${keep.size} $u\n")
        fun list(x: Collection<Int>) = x.mapNotNull { idx[it] }.sorted().joinToString(",").ifEmpty { "-" }
        var dropped = 0
        for (e in keep) {
            val en = mem.entries[e]
            val cov = rel(covBy, e)
            val hid = if (e in open0) emptyList() else en.above.filter { it in idx && it !in cov && overlap(en, mem.entries[it]) >= 0.5f }
            sb.append("${en.l} ${en.t} ${en.r} ${en.b} ${list(cov)} ${list(hid)} ${if (e in open0) 1 else 0} L:${list(rel(sideL, e))} R:${list(rel(sideR, e))}\n")
        }
        dropped = mem.entries.size - keep.size
        println("positions ${mem.entries.size}, kept ${keep.size} (dropped $dropped: seen once or unexplained); open at start ${keep.count { it in open0 }}")
        for (e in keep) if (e !in open0) println("  hidden at start: (${mem.entries[e].l},${mem.entries[e].t}) seen ${seen[e]} frames, above=${mem.entries[e].above.map { "(${mem.entries[it].l},${mem.entries[it].t})" }}")
        out.writeText(sb.toString())
        println("wrote ${out.path}")
    }
}

/** 檢查模擬器版面：開局看得到幾張、可點幾張（和實機開局畫面比對用） */
class WorldCheckTool {
    @Test fun check() {
        val path = System.getProperty("worldCheck") ?: return
        val w = StrategySimTool.loadWorld(path)
        val r = StrategySimTool.play(w, 7, "v21", null, maxMoves = 0)
        println("world ${w.n} tiles; result=${r.end}")
        println("opening: visible=${StrategySimTool.lastVisible} free=${StrategySimTool.lastFree}")
    }
}
