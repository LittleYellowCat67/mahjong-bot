import tw.mj.bot.*
import javax.imageio.ImageIO
import java.io.File
fun main(a: Array<String>) { var t=0; var f=0; val falses=ArrayList<String>(); val trues=ArrayList<String>()
 for (p in a) { val b = ImageIO.read(File(p)) ?: continue; val img = Img(b.width,b.height,b.getRGB(0,0,b.width,b.height,null,0,b.width)); if (AdX.blackout(img)) {t++; trues+=File(p).name} else {f++; falses+=File(p).name} }
 println("black=$t not=$f"); println("TRUE: "+trues.take(200).joinToString(" ")); }
