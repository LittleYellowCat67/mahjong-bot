package tw.mj.bot

import java.io.File
import java.io.FileInputStream
import javax.imageio.ImageIO

/**
 * 測試共用：內建圖庫與實機 log 的截圖（src/test/resources/frames/<log 時間>_<步數>.jpg）。
 * Gradle 的單元測試以模組目錄（app/）為工作目錄。
 */
object Fixtures {
    private var loaded = false

    fun bank() {
        if (!loaded) {
            FileInputStream(File("src/main/assets/tiles.bin")).use { TileBank.load(it) }
            loaded = true
        }
        TileBank.resetOnline()
        Recognizer.reset()
    }

    fun img(name: String): Img {
        val f = File("src/test/resources/frames/$name.jpg")
        val b = ImageIO.read(f) ?: error("cannot read $f")
        return Img(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width))
    }

    fun cls(name: String): Int = (0 until TileBank.bankClasses).first { TileBank.name(it) == name }

    class Run(val a: Analysis, val rf: RecFrame, val plan: Plan)

    fun run(name: String, rechecks: Int = 0): Run {
        bank()
        val a = Vision.analyze(img(name))
        val rf = Recognizer.recognize(a)
        return Run(a, rf, Planner.plan(rf, emptyList(), null, rechecks))
    }

    fun tileAt(a: Analysis, l: Int, t: Int): Int =
        a.tiles.indices.firstOrNull { kotlin.math.abs(a.tiles[it].l - l) <= 4 && kotlin.math.abs(a.tiles[it].t - t) <= 4 }
            ?: error("no tile near ($l,$t): ${a.tiles}")
}
