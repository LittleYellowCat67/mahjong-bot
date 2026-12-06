package android.view;
@SuppressWarnings("all")
public interface WindowManager  {
void addView(android.view.View v, android.view.ViewGroup.LayoutParams p); void removeView(android.view.View v); void updateViewLayout(android.view.View v, android.view.ViewGroup.LayoutParams p); void removeViewImmediate(android.view.View v); Display getDefaultDisplay(); WindowMetrics getMaximumWindowMetrics(); WindowMetrics getCurrentWindowMetrics();
class LayoutParams extends android.view.ViewGroup.MarginLayoutParams { public static final int TYPE_ACCESSIBILITY_OVERLAY=2032, TYPE_APPLICATION_OVERLAY=2038, FLAG_NOT_FOCUSABLE=8, FLAG_NOT_TOUCHABLE=16, FLAG_NOT_TOUCH_MODAL=32, FLAG_LAYOUT_IN_SCREEN=256, FLAG_LAYOUT_NO_LIMITS=512, FLAG_KEEP_SCREEN_ON=128, FLAG_WATCH_OUTSIDE_TOUCH=0x40000, FLAG_HARDWARE_ACCELERATED=0x1000000, LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES=1, LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS=3;
 public int x, y, type, flags, format, gravity, layoutInDisplayCutoutMode; public float alpha; public android.os.IBinder token; public CharSequence title;
 public LayoutParams(){super(0,0);} public LayoutParams(int w,int h,int t,int f,int fmt){super(w,h);} public LayoutParams(int w,int h,int x,int y,int t,int f,int fmt){super(w,h);} public void setTitle(CharSequence t){} public void setFitInsetsTypes(int t){} }
}
