package android.graphics;
@SuppressWarnings("all")
public class Bitmap  {
public enum Config { ARGB_8888, RGB_565, ALPHA_8, HARDWARE } public enum CompressFormat { JPEG, PNG, WEBP }
public static Bitmap createBitmap(int w,int h,Config c){return null;} public static Bitmap createBitmap(int[] px,int w,int h,Config c){return null;} public static Bitmap createBitmap(int[] px,int off,int stride,int w,int h,Config c){return null;} public static Bitmap createBitmap(Bitmap s,int x,int y,int w,int h){return null;}
public static Bitmap createScaledBitmap(Bitmap b,int w,int h,boolean f){return null;} public static Bitmap wrapHardwareBuffer(android.hardware.HardwareBuffer b, ColorSpace cs){return null;}
public Bitmap copy(Config c,boolean m){return null;} public int getWidth(){return 0;} public int getHeight(){return 0;} public void getPixels(int[] p,int off,int stride,int x,int y,int w,int h){} public void setPixels(int[] p,int off,int stride,int x,int y,int w,int h){}
public boolean compress(CompressFormat f,int q,java.io.OutputStream o){return false;} public void recycle(){} public boolean isRecycled(){return false;} public void copyPixelsFromBuffer(java.nio.Buffer b){} public int getRowBytes(){return 0;} public Config getConfig(){return null;} public int getPixel(int x,int y){return 0;} public void eraseColor(int c){} public int getByteCount(){return 0;}
}
