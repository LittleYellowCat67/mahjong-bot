package android.media;
@SuppressWarnings("all")
public class ImageReader implements AutoCloseable {
public static ImageReader newInstance(int w,int h,int f,int max){return null;} public android.view.Surface getSurface(){return null;} public Image acquireLatestImage(){return null;} public Image acquireNextImage(){return null;} public void close(){} public void setOnImageAvailableListener(OnImageAvailableListener l, android.os.Handler h){} public int getWidth(){return 0;} public int getHeight(){return 0;}
public interface OnImageAvailableListener { void onImageAvailable(ImageReader r); }
}
