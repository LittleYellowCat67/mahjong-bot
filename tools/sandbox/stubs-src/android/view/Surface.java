package android.view;
@SuppressWarnings("all")
public class Surface  {
public static final int ROTATION_0=0, ROTATION_90=1, ROTATION_180=2, ROTATION_270=3; public void release(){} public boolean isValid(){return true;} public android.graphics.Canvas lockCanvas(android.graphics.Rect r){return null;} public android.graphics.Canvas lockHardwareCanvas(){return null;} public void unlockCanvasAndPost(android.graphics.Canvas c){} public Surface(android.graphics.SurfaceTexture t){}
}
