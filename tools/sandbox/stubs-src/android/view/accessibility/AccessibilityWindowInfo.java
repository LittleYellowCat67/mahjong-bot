package android.view.accessibility;
@SuppressWarnings("all")
public class AccessibilityWindowInfo  {
public static final int TYPE_APPLICATION=1, TYPE_INPUT_METHOD=2, TYPE_SYSTEM=3, TYPE_ACCESSIBILITY_OVERLAY=4, TYPE_SPLIT_SCREEN_DIVIDER=5; public int getType(){return 0;} public int getLayer(){return 0;} public AccessibilityNodeInfo getRoot(){return null;} public void getBoundsInScreen(android.graphics.Rect r){} public boolean isActive(){return false;} public boolean isFocused(){return false;} public CharSequence getTitle(){return null;} public int getId(){return 0;} public int getDisplayId(){return 0;} public void recycle(){}
}
