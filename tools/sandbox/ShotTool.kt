import tw.mj.bot.*
import java.io.File
import java.io.FileInputStream
import javax.imageio.ImageIO
fun main(a: Array<String>) {
  FileInputStream(File(a[0])).use { TileBank.load(it) }
  for (p in a.drop(1)) {
    TileBank.resetOnline(); Recognizer.reset()
    val b = ImageIO.read(File(p)); val img = Img(b.width,b.height,b.getRGB(0,0,b.width,b.height,null,0,b.width)).scaledToWidth(Vision.W)
    val an = Vision.analyze(img)
    println("== $p tiles=${an.tiles.size} tray=${an.tray.size} cap=${an.trayCap} trayVisible=${an.trayVisible} oosLike=${an.looksLikeOutOfSpace}")
    println("lone=" + Vision.loneTiles(img).joinToString { it.joinToString(",") })
    val rf = Recognizer.recognize(an)
    val pl = Planner.plan(rf, emptyList(), null, 2)
    println(pl.status.toString()+" "+pl.why); println(pl.detail.take(1500))
  }
}
