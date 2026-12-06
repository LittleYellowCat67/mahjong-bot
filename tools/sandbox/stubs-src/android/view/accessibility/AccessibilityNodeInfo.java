package android.view.accessibility;
@SuppressWarnings("all")
public class AccessibilityNodeInfo  {
public static final int ACTION_CLICK=16, ACTION_LONG_CLICK=32, ACTION_SCROLL_FORWARD=4096, ACTION_SCROLL_BACKWARD=8192, ACTION_FOCUS=1;
public CharSequence getText(){return null;} public CharSequence getContentDescription(){return null;} public String getViewIdResourceName(){return null;} public CharSequence getClassName(){return null;} public CharSequence getPackageName(){return null;}
public void getBoundsInScreen(android.graphics.Rect r){} public boolean isClickable(){return false;} public boolean isVisibleToUser(){return false;} public boolean isEnabled(){return false;} public boolean isScrollable(){return false;} public boolean isCheckable(){return false;} public boolean isLongClickable(){return false;} public boolean isFocusable(){return false;}
public int getChildCount(){return 0;} public AccessibilityNodeInfo getChild(int i){return null;} public AccessibilityNodeInfo getParent(){return null;} public boolean performAction(int a){return false;} public boolean performAction(int a, android.os.Bundle b){return false;} public void recycle(){} public boolean refresh(){return false;} public AccessibilityWindowInfo getWindow(){return null;} public int getWindowId(){return 0;}
public java.util.List<AccessibilityNodeInfo> findAccessibilityNodeInfosByText(String t){return null;} public java.util.List<AccessibilityNodeInfo> findAccessibilityNodeInfosByViewId(String t){return null;} public CharSequence getHintText(){return null;} public CharSequence getTooltipText(){return null;} public CharSequence getPaneTitle(){return null;} public CharSequence getStateDescription(){return null;}
}
