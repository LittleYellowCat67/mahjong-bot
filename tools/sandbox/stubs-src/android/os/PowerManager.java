package android.os;
@SuppressWarnings("all")
public class PowerManager  {
public boolean isInteractive(){return true;} public WakeLock newWakeLock(int f,String t){return null;} public static final int PARTIAL_WAKE_LOCK=1, SCREEN_BRIGHT_WAKE_LOCK=10; public class WakeLock { public void acquire(){} public void acquire(long t){} public void release(){} public boolean isHeld(){return false;} }
}
