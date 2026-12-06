package android.content.pm;
@SuppressWarnings("all")
public abstract class PackageManager  {

public static final int GET_ACTIVITIES=1, MATCH_DEFAULT_ONLY=0x10000;
public static class NameNotFoundException extends Exception {}
public abstract ActivityInfo getActivityInfo(android.content.ComponentName c,int f) throws NameNotFoundException;
public abstract android.content.Intent getLaunchIntentForPackage(String p);
public abstract ApplicationInfo getApplicationInfo(String p,int f) throws NameNotFoundException;
public abstract CharSequence getApplicationLabel(ApplicationInfo i);
public abstract PackageInfo getPackageInfo(String p,int f) throws NameNotFoundException;
public abstract ResolveInfo resolveActivity(android.content.Intent i,int f);

}
