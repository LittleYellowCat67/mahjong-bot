import tw.mj.bot.*
import java.io.File
import javax.imageio.ImageIO
fun main(a: Array<String>) {
  val b = ImageIO.read(File(a[0])); val img = Img(b.width,b.height,b.getRGB(0,0,b.width,b.height,null,0,b.width)).scaledToWidth(Vision.W)
  Vision.dbg = intArrayOf(a[1].toInt(), a[2].toInt(), a[3].toInt(), a[4].toInt()); Vision.dbgOut.setLength(0)
  Vision.analyze(img); print(Vision.dbgOut)
}
