package android.media.projection;
@SuppressWarnings("all")
public class MediaProjection  {
public android.hardware.display.VirtualDisplay createVirtualDisplay(String n,int w,int h,int d,int f,android.view.Surface s,android.hardware.display.VirtualDisplay.Callback cb,android.os.Handler hd){return null;} public void stop(){} public void registerCallback(Callback c, android.os.Handler h){} public void unregisterCallback(Callback c){}
public static abstract class Callback { public void onStop(){} public void onCapturedContentResize(int w,int h){} public void onCapturedContentVisibilityChanged(boolean v){} }
}
