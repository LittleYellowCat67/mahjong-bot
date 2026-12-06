package android.app;
@SuppressWarnings("all")
public abstract class Service extends android.content.ContextWrapper {
public abstract android.os.IBinder onBind(android.content.Intent i); public void onCreate(){} public void onDestroy(){} public int onStartCommand(android.content.Intent i,int f,int s){return 0;}
public final void startForeground(int id, Notification n){} public final void startForeground(int id, Notification n, int type){} public final void stopForeground(int f){} public final void stopForeground(boolean r){} public final void stopSelf(){}
public static final int START_NOT_STICKY=2, START_STICKY=1, STOP_FOREGROUND_REMOVE=1; public void onTaskRemoved(android.content.Intent i){} public void onConfigurationChanged(android.content.res.Configuration c){} public void onLowMemory(){} public void onTrimMemory(int l){}
}
