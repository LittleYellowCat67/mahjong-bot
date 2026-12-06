package android.provider;
@SuppressWarnings("all")
public class Settings  {
public static final String ACTION_ACCESSIBILITY_SETTINGS="a", ACTION_MANAGE_OVERLAY_PERMISSION="o", ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS="b", ACTION_APPLICATION_DETAILS_SETTINGS="d", ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS="i";
public static boolean canDrawOverlays(android.content.Context c){return false;}
public static class Secure { public static final String ENABLED_ACCESSIBILITY_SERVICES="e", ACCESSIBILITY_ENABLED="ae"; public static String getString(android.content.ContentResolver r,String n){return null;} public static int getInt(android.content.ContentResolver r,String n,int d){return 0;} }
public static class Global { public static float getFloat(android.content.ContentResolver r,String n,float d){return 0;} public static final String ANIMATOR_DURATION_SCALE="a", TRANSITION_ANIMATION_SCALE="t", WINDOW_ANIMATION_SCALE="w"; }
}
