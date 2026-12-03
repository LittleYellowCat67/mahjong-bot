package tw.mj.bot

import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import javax.imageio.ImageIO

/**
 * 重新產生內建圖庫 app/src/main/assets/tiles.bin（平常不執行）。
 *
 *   ./gradlew :app:testDebugUnitTest --tests '*BankBuildTool*' -DbankLogs=<放 mahjongbot_log_* 資料夾的目錄> [-DbankOut=<輸出檔>]
 *
 * 輸入：tools/tile_labels.csv（session, frame, kind, index, l, t, label；人工核對過的牌面標註）與對應的實機截圖。
 * 每張被標註的牌由「手機上同一套」Vision 取出牌面，依遊戲牌種分組；每種挑 10 個盤面樣本 + 最多 4 個托盤樣本，
 * 用最遠點取樣（彼此差異最大）涵蓋陰影、位置、托盤縮圖等變化。
 * 新增牌種（例如四萬、風牌）時：把含有該牌的 log 放進來、在 CSV 加上標註，再執行本工具。
 */
class BankBuildTool {
    private fun fps(faces: List<IntArray>, k: Int): List<IntArray> {
        if (faces.isEmpty()) return emptyList()
        val pick = arrayListOf(faces[0])
        val d = FloatArray(faces.size) { TileBank.dist(faces[it], faces[0], null) }
        while (pick.size < k) {
            var bi = -1; var bd = 0f
            for (i in faces.indices) if (d[i] > bd) { bd = d[i]; bi = i }
            if (bi < 0) break
            pick.add(faces[bi])
            for (i in faces.indices) d[i] = minOf(d[i], TileBank.dist(faces[i], faces[bi], null))
        }
        return pick
    }

    @Test fun build() {
        val root = System.getProperty("bankLogs")?.takeIf { it.isNotEmpty() }?.let { File(it) } ?: return
        val out = File(System.getProperty("bankOut")?.takeIf { it.isNotEmpty() } ?: "src/main/assets/tiles.bin")
        val rows = File("../tools/tile_labels.csv").readLines().drop(1).map { it.split(',') }
        val byFrame = rows.groupBy { it[0] to it[1] }
        val board = HashMap<String, ArrayList<IntArray>>(); val tray = HashMap<String, ArrayList<IntArray>>()
        var missing = 0
        for ((key, rs) in byFrame) {
            val dir = root.listFiles()?.firstOrNull { it.name.endsWith(key.first) } ?: run { missing += rs.size; null } ?: continue
            val f = File(dir, "frames/${key.second}.jpg"); if (!f.exists()) { missing += rs.size; continue }
            val b = ImageIO.read(f)
            val a = Vision.analyze(Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width)))
            for (r in rs) {
                val face = if (r[2] == "tray") a.tray.firstOrNull { it.index == r[3].toInt() }?.face
                else a.tiles.firstOrNull { kotlin.math.abs(it.l - r[4].toInt()) <= 3 && kotlin.math.abs(it.t - r[5].toInt()) <= 3 }?.face
                if (face == null || !face.full) { missing++; continue }
                (if (r[2] == "tray") tray else board).getOrPut(r[6]) { ArrayList() }.add(face.v)
            }
        }
        val names = (board.keys + tray.keys).toSortedSet().toList()
        DataOutputStream(FileOutputStream(out)).use { o ->
            o.write("MJTB".toByteArray()); o.writeInt(1); o.writeInt(Face.W); o.writeInt(Face.H); o.writeInt(names.size)
            names.forEach { o.writeUTF(it) }
            val picks = names.indices.flatMap { c -> (fps(board[names[c]] ?: emptyList(), 10) + fps(tray[names[c]] ?: emptyList(), 4)).map { c to it } }
            o.writeInt(picks.size)
            for ((c, v) in picks) { o.writeShort(c); v.forEach { o.writeByte(it) } }
            println("tiles.bin: ${names.size} classes, ${picks.size} templates -> $out (labels not found in the logs given: $missing)")
        }
    }
}
