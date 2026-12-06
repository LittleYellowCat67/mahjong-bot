package android.content;
@SuppressWarnings("all")
public abstract class Context  {

public static final int MODE_PRIVATE=0; public static final String WINDOW_SERVICE="window"; public static final String MEDIA_PROJECTION_SERVICE="media_projection";
public static final String NOTIFICATION_SERVICE="notification"; public static final String ACTIVITY_SERVICE="activity"; public static final String DISPLAY_SERVICE="display";
public static final int RECEIVER_NOT_EXPORTED=4;
public SharedPreferences getSharedPreferences(String n,int m){return null;}
public Object getSystemService(String n){return null;}
public <T> T getSystemService(Class<T> c){return null;}
public android.content.res.Resources getResources(){return null;}
public android.content.pm.PackageManager getPackageManager(){return null;}
public String getPackageName(){return null;}
public java.io.File getFilesDir(){return null;}
public java.io.File getCacheDir(){return null;}
public java.io.File getExternalFilesDir(String t){return null;}
public ContentResolver getContentResolver(){return null;}
public Context getApplicationContext(){return null;}
public void startActivity(Intent i){}
public ComponentName startService(Intent i){return null;}
public ComponentName startForegroundService(Intent i){return null;}
public boolean stopService(Intent i){return false;}
public android.view.Display getDisplay(){return null;}
public Context createDisplayContext(android.view.Display d){return null;}
public Context createWindowContext(int type, android.os.Bundle b){return null;}
public Context createWindowContext(android.view.Display d,int type, android.os.Bundle b){return null;}
public android.content.pm.ApplicationInfo getApplicationInfo(){return null;}
public android.os.Looper getMainLooper(){return null;}
public String getString(int id){return null;}

public android.content.res.AssetManager getAssets(){return null;}
}
