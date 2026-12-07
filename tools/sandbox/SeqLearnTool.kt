import tw.mj.bot.*
import java.io.File
import java.io.FileInputStream
import javax.imageio.ImageIO
import java.awt.image.BufferedImage
fun main(a: Array<String>) {
  FileInputStream(File(a[0])).use { TileBank.load(it) }
  TileBank.resetOnline(); Recognizer.reset()
  var free = 0; var sure = 0; var frames = 0
  var cur = ""
  Trace.sink = { m -> if (m.contains("新牌面") || m.contains("看起來一樣")) println(cur + " " + m.trim()) }
  for (p in a.drop(2)) {
    val b = ImageIO.read(File(p)) ?: continue
    val img = Img(b.width,b.height,b.getRGB(0,0,b.width,b.height,null,0,b.width)).scaledToWidth(Vision.W)
    if (!Vision.trayVisible(img)) continue
    cur = File(p).name
    val an = Vision.analyze(img); val rf = Recognizer.recognize(an); frames++
    for ((i,t) in an.tiles.withIndex()) if (!t.covered && !t.sideLocked) { free++; if (rf.rec[i]?.sure == true) sure++ }
  }
  val faces = TileBank.sheetFaces().filter { it.first.startsWith("N") }
  println("frames=$frames free=$free sure=$sure (%.0f%%) online=${faces.size}: ".format(100f*sure/free) + faces.joinToString(" ") { it.first })
  // contact sheet
  val cw = Face.W * 3; val ch = Face.H * 3; val cols = 10
  val out = BufferedImage(cols * cw, ((faces.size + cols - 1) / cols).coerceAtLeast(1) * ch, BufferedImage.TYPE_INT_RGB)
  for ((k, f) in faces.withIndex()) { val v = f.second
    for (y in 0 until ch) for (x in 0 until cw) { val i = ((y / 3) * Face.W + (x / 3)) * 3
      out.setRGB((k % cols) * cw + x, (k / cols) * ch + y, (v[i] shl 16) or (v[i+1] shl 8) or v[i+2]) } }
  ImageIO.write(out, "png", File(a[1]))
}
