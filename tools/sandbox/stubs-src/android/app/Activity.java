package android.app;
@SuppressWarnings("all")
public class Activity extends android.content.ContextWrapper {
public void onCreate(android.os.Bundle b){} public void onResume(){} public void onPause(){} public void onDestroy(){} public void onStart(){} public void onStop(){}
public void setContentView(android.view.View v){} public void startActivityForResult(android.content.Intent i,int r){} public void onActivityResult(int a,int b,android.content.Intent d){}
public android.view.Window getWindow(){return null;} public void finish(){} public void runOnUiThread(Runnable r){} public android.view.WindowManager getWindowManager(){return null;}
public android.content.Intent getIntent(){return null;} public void requestPermissions(String[] p,int r){} public void onRequestPermissionsResult(int r,String[] p,int[] g){} public void setTitle(CharSequence t){}
public static final int RESULT_OK=-1, RESULT_CANCELED=0; public void onNewIntent(android.content.Intent i){} public boolean isFinishing(){return false;} public void recreate(){}
public final <T extends android.view.View> T findViewById(int id){return null;}
}
