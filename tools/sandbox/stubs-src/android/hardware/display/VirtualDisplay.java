package android.hardware.display;
@SuppressWarnings("all")
public class VirtualDisplay  {
public void release(){} public void setSurface(android.view.Surface s){} public void resize(int w,int h,int d){} public android.view.Display getDisplay(){return null;} public android.view.Surface getSurface(){return null;} public static abstract class Callback { public void onPaused(){} public void onResumed(){} public void onStopped(){} }
}
