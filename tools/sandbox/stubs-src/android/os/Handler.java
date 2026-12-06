package android.os;
@SuppressWarnings("all")
public class Handler  {
public Handler(){} public Handler(Looper l){} public boolean post(Runnable r){return true;} public boolean postDelayed(Runnable r,long d){return true;} public void removeCallbacks(Runnable r){} public void removeCallbacksAndMessages(Object o){} public Looper getLooper(){return null;}
}
