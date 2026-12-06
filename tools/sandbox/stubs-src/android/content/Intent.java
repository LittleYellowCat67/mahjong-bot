package android.content;
@SuppressWarnings("all")
public class Intent implements android.os.Parcelable {

public static final int FLAG_ACTIVITY_NEW_TASK=0x10000000, FLAG_ACTIVITY_CLEAR_TASK=0x8000, FLAG_ACTIVITY_RESET_TASK_IF_NEEDED=0x200000, FLAG_ACTIVITY_CLEAR_TOP=0x4000000, FLAG_ACTIVITY_SINGLE_TOP=0x20000000, FLAG_GRANT_READ_URI_PERMISSION=1, FLAG_ACTIVITY_NO_ANIMATION=0x10000;
public static final String ACTION_VIEW="v", ACTION_SEND="s", EXTRA_STREAM="es", ACTION_MAIN="m", CATEGORY_LAUNCHER="l", EXTRA_TEXT="t", ACTION_SEND_MULTIPLE="sm", EXTRA_SUBJECT="sub";
public Intent(){} public Intent(String a){} public Intent(String a, android.net.Uri u){} public Intent(Context c, Class<?> k){}
public Intent addFlags(int f){return this;} public Intent setFlags(int f){return this;} public Intent putExtra(String k,int v){return this;} public Intent putExtra(String k,String v){return this;}
public Intent putExtra(String k,boolean v){return this;} public Intent putExtra(String k,long v){return this;} public Intent putExtra(String k,android.os.Parcelable v){return this;} public Intent putExtra(String k,Intent v){return this;}
public Intent putParcelableArrayListExtra(String k, java.util.ArrayList<? extends android.os.Parcelable> v){return this;}
public Intent setType(String t){return this;} public Intent setPackage(String p){return this;} public Intent setData(android.net.Uri u){return this;} public Intent setDataAndType(android.net.Uri u,String t){return this;}
public int getIntExtra(String k,int d){return 0;} public String getStringExtra(String k){return null;} public boolean getBooleanExtra(String k,boolean d){return false;} public long getLongExtra(String k,long d){return 0;}
public <T> T getParcelableExtra(String k, Class<T> c){return null;} public <T extends android.os.Parcelable> T getParcelableExtra(String k){return null;}
public String getAction(){return null;} public Intent setAction(String a){return this;} public Intent addCategory(String c){return this;} public ComponentName getComponent(){return null;}
public static Intent createChooser(Intent t, CharSequence title){return null;}

public static final String CATEGORY_HOME="h";
public String getType(){return null;}
}
