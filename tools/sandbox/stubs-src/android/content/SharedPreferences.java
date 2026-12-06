package android.content;
@SuppressWarnings("all")
public interface SharedPreferences  {

String getString(String k,String d); int getInt(String k,int d); long getLong(String k,long d); boolean getBoolean(String k,boolean d); float getFloat(String k,float d);
boolean contains(String k); java.util.Map<String,?> getAll(); Editor edit();
interface Editor { Editor putString(String k,String v); Editor putInt(String k,int v); Editor putLong(String k,long v); Editor putBoolean(String k,boolean v); Editor putFloat(String k,float v); Editor remove(String k); Editor clear(); void apply(); boolean commit(); }

}
