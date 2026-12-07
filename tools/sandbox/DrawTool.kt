import tw.mj.bot.*
import java.io.File
import java.io.FileInputStream
import javax.imageio.ImageIO
import java.awt.Color
import java.awt.BasicStroke
import java.awt.Font
fun main(a: Array<String>) {
  FileInputStream(File(a[0])).use { TileBank.load(it) }
  val b = ImageIO.read(File(a[1])); val img = Img(b.width,b.height,b.getRGB(0,0,b.width,b.height,null,0,b.width)).scaledToWidth(Vision.W)
  val an = Vision.analyze(img)
  val g = b.createGraphics(); g.stroke = BasicStroke(3f); g.font = Font("SansSerif", Font.BOLD, 18)
  val k = b.width.toFloat() / Vision.W
  for ((i,t) in an.tiles.withIndex()) {
    g.color = when { t.covered -> Color(0,120,255); t.sideLocked -> Color(255,160,0); else -> Color(255,0,0) }
    if (t.inferred) g.stroke = BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(6f,6f), 0f) else g.stroke = BasicStroke(3f)
    g.drawRect((t.l*k).toInt(), (t.t*k).toInt(), ((t.r-t.l)*k).toInt(), ((t.b-t.t)*k).toInt())
    g.drawString("$i", (t.l*k+4).toInt(), (t.t*k+20).toInt())
    println("$i (${t.l},${t.t})-(${t.r},${t.b}) cov=${t.covered} side=${t.sideLocked} inf=${t.inferred} face=${t.face?.full}")
  }
  ImageIO.write(b, "png", File(a[2]))
}
