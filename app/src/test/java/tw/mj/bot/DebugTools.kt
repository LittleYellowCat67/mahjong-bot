package tw.mj.bot

import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * v2.5 除錯工具（只在指定系統屬性時執行，平常的測試什麼都不做）：
 *  - FaceDebugTool：-DfaceDebug=截圖[,…] -DfacePos=l:t,… 指定位置牌面的偵測來源、緞帶、牌面、彼此距離
 *  - SeqRecogTool：-DseqReplay=log 資料夾 -DseqFrom= -DseqTo= 依序辨識（辨識器狀態延續），印出可點但認不得的牌
 *  - BadgeAuditTool：-DbadgeAudit=資料夾[,…] 全部截圖的 IQ 緞帶偵測，舊規則和 v2.5 不同的牌
 *  - PlanProbeTool：-DplanProbe=測試截圖名[,…] 對測試截圖跑一次規劃
 */

/** 除錯：-DfaceDebug=frame.jpg[,frame2.jpg…] -DfacePos=l:t,l:t… 列出指定位置牌面的資訊與彼此距離 */
class FaceDebugTool {
    @Test fun debug() {
        val files = System.getProperty("faceDebug")?.split(',') ?: return
        val pos = (System.getProperty("facePos") ?: "").split(',').filter { it.isNotEmpty() }.map { it.split(':').map { v -> v.toInt() } }
        Fixtures.bank()
        for (fn in files) {
            val b = ImageIO.read(File(fn))
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            val a = Vision.analyze(img)
            println("== $fn tiles=${a.tiles.size} unit=${a.unit}")
            val sel = pos.mapNotNull { p -> a.tiles.firstOrNull { kotlin.math.abs(it.l - p[0]) <= 12 && kotlin.math.abs(it.t - p[1]) <= 12 }.also { if (it == null) println("  no tile near ${p}") } }
            for (t in sel) {
                val f = t.face
                val ix = a.tiles.indexOf(t); val src = if (ix < a.seeds) "seed" else if (ix < a.seeds + (a.scan?.added?.size ?: 0)) "scan" else "picture"
                println("  ($t) src=$src g=(${t.gi},${t.gj},${t.gz},c${t.gc}) coverers=${t.coverers.map { a.tiles[it] }} free=${t.free} cov=${t.covered} side=${t.leftN}/${t.rightN} inferred=${t.inferred} badge=${t.badge} face=${f?.let { "full=${it.full} measured=${it.measured} vis=${it.visibleCells} rect=(${it.x0},${it.y0})-(${it.x1},${it.y1}) bank=${TileBank.classify(it)}" }}")
            }
            for (p in sel.indices) for (q in p + 1 until sel.size) {
                val fa = sel[p].face ?: continue; val fb = sel[q].face ?: continue
                println("    d(${sel[p]},${sel[q]}) = %.1f".format(TileBank.dist(fa.v, fb.v, Face.bothVisible(fa, fb))))
            }
        }
    }
}

/** 除錯：-DseqReplay=logdir -DseqFrom=71 -DseqTo=130 依序辨識（Recognizer 狀態延續），印出未確定的可點牌 */
class SeqRecogTool {
    @Test fun run() {
        val dir = System.getProperty("seqReplay") ?: return
        val from = System.getProperty("seqFrom")!!.toInt(); val to = System.getProperty("seqTo")!!.toInt()
        Fixtures.bank()
        Trace.sink = { println(it) }
        for (s in from..to) {
            val f = File(dir, "frames/%06d.jpg".format(s)); if (!f.exists()) continue
            val b = ImageIO.read(f)
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            val a = Vision.analyze(img)
            val rf = Recognizer.recognize(a)
            val unk = a.tiles.indices.filter { a.tiles[it].free && rf.type[it] < 0 }
            println("#$s tiles=${a.tiles.size} online=${TileBank.onlineClasses} unknown free: " + unk.joinToString(" ") { "${a.tiles[it]}${rf.rec[it]}" } +
                "  pengu: " + a.tiles.indices.filter { i -> (System.getProperty("seqPos") ?: "250:470,96:739,22:955").split(',').map { it.split(':').let { p -> p[0].toInt() to p[1].toInt() } }.any { (x, y) -> kotlin.math.abs(a.tiles[i].l - x) <= 4 && kotlin.math.abs(a.tiles[i].t - y) <= 4 } }.joinToString(" ") { "${a.tiles[it]}=${TileBank.name(rf.type[it])}" })
        }
    }
}

/** -DbadgeAudit=dir1,dir2 全部截圖：緞帶偵測（舊規則 vs v2.5）不同的牌 */
class BadgeAuditTool {
    @Test fun audit() {
        val dirs = System.getProperty("badgeAudit")?.split(',') ?: return
        var same = 0; var lost = 0; var both = 0
        for (d in dirs) for (f in File(d).listFiles()!!.filter { it.name.endsWith(".jpg") }.sortedBy { it.name }) {
            val b = ImageIO.read(f) ?: continue
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            Vision.badgeStrict = false
            val a0 = Vision.analyze(img)
            Vision.badgeStrict = true
            val a1 = Vision.analyze(img)
            val old = a0.tiles.filter { it.badge }.map { it.toString() }.toSet()
            val new = a1.tiles.filter { it.badge }.map { it.toString() }.toSet()
            both += new.size
            if (old != new) { lost += (old - new).size; println("${f.name}: old=$old new=$new") } else same++
        }
        println("frames same=$same; badges kept=$both, removed=$lost")
    }
}

/** 除錯：-DplanProbe=185212_000113,… 對測試截圖跑一次規劃（托盤用畫面判讀） */
class PlanProbeTool {
    @Test fun probe() {
        val names = System.getProperty("planProbe")?.split(',') ?: return
        for (n in names) {
            val r = Fixtures.run(n)
            println("== $n: [${r.plan.status}] ${r.plan.why} ${r.plan.tile}")
            println(r.plan.detail.lines().filter { it.contains("候選") || it.contains("排除") || it.contains("托盤（") }.joinToString("\n"))
        }
    }
}

/** -DdealAudit=log 資料夾 -DdealFrames=103,122,… 依序把每次開局交給經驗圖判定牌局身分（辨識器狀態延續） */
class DealAuditTool {
    @Test fun audit() {
        val dir = System.getProperty("dealAudit") ?: return
        val frames = System.getProperty("dealFrames")!!.split(',').map { it.trim().toInt() }
        Fixtures.bank()
        val e = Experience()
        for (s in frames) {
            val b = ImageIO.read(File(dir, "frames/%06d.jpg".format(s)))
            val img = Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)).scaledToWidth(Vision.W)
            val a = Vision.analyze(img)
            val rf = Recognizer.recognize(a)
            val fp = DealIdentity.of(a, rf)
            val v = e.startAttempt(fp)
            println("\n#$s 牌=${a.tiles.size} 認得=${fp.known} → $v；${e.summary()}")
        }
    }
}
