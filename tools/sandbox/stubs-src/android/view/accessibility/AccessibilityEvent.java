package android.view.accessibility;
@SuppressWarnings("all")
public class AccessibilityEvent  {
public static final int TYPE_WINDOW_STATE_CHANGED=32, TYPE_WINDOW_CONTENT_CHANGED=2048, TYPE_WINDOWS_CHANGED=0x400000, TYPE_VIEW_CLICKED=1; public int getEventType(){return 0;} public CharSequence getPackageName(){return null;} public CharSequence getClassName(){return null;} public AccessibilityNodeInfo getSource(){return null;} public java.util.List<CharSequence> getText(){return null;}
}
