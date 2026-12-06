import tw.mj.bot.*
import javax.imageio.ImageIO
import java.io.File
fun main(a: Array<String>) { for (p in a) { val b = ImageIO.read(File(p)); var img = Img(b.width,b.height,b.getRGB(0,0,b.width,b.height,null,0,b.width)); if (img.w<700) img=up(img)
 val sb=StringBuilder(); val t=System.nanoTime(); val h=AdX.find(img, log=sb); println("${File(p).name} -> $h ${(System.nanoTime()-t)/1000000}ms") } }
fun up(i: Img): Img { val o=IntArray(i.w*2*i.h*2){ val x=(it%(i.w*2))/2; val y=(it/(i.w*2))/2; i.px[y*i.w+x]}; return Img(i.w*2,i.h*2,o) }
