package android.accessibilityservice;
@SuppressWarnings("all")
public abstract class AccessibilityService extends android.app.Service {
public static final int GLOBAL_ACTION_BACK=1, GLOBAL_ACTION_HOME=2, GLOBAL_ACTION_RECENTS=3, GLOBAL_ACTION_NOTIFICATIONS=4, GLOBAL_ACTION_TAKE_SCREENSHOT=9; public static final int ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT=3;
public abstract void onAccessibilityEvent(android.view.accessibility.AccessibilityEvent e); public abstract void onInterrupt(); protected void onServiceConnected(){} public boolean onUnbind(android.content.Intent i){return false;}
public final boolean performGlobalAction(int a){return false;} public android.view.accessibility.AccessibilityNodeInfo getRootInActiveWindow(){return null;} public java.util.List<android.view.accessibility.AccessibilityWindowInfo> getWindows(){return null;}
public final boolean dispatchGesture(GestureDescription g, GestureResultCallback cb, android.os.Handler h){return false;} public void clearCache(){} public boolean clearCachedSubtree(android.view.accessibility.AccessibilityNodeInfo n){return false;} public final void disableSelf(){}
public void takeScreenshot(int displayId, java.util.concurrent.Executor ex, TakeScreenshotCallback cb){} public AccessibilityServiceInfo getServiceInfo(){return null;} public void setServiceInfo(AccessibilityServiceInfo i){} public android.os.IBinder onBind(android.content.Intent i){return null;}
public static abstract class GestureResultCallback { public void onCompleted(GestureDescription g){} public void onCancelled(GestureDescription g){} }
public interface TakeScreenshotCallback { void onSuccess(ScreenshotResult r); void onFailure(int code); }
public static final class ScreenshotResult { public android.hardware.HardwareBuffer getHardwareBuffer(){return null;} public android.graphics.ColorSpace getColorSpace(){return null;} public long getTimestamp(){return 0;} }
}
