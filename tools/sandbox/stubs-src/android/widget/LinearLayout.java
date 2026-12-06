package android.widget;
@SuppressWarnings("all")
public class LinearLayout extends android.view.ViewGroup {
public static final int VERTICAL=1, HORIZONTAL=0; public LinearLayout(android.content.Context c){super(c);} public void setOrientation(int o){} public void setGravity(int g){}
public static class LayoutParams extends android.view.ViewGroup.MarginLayoutParams { public float weight; public int gravity; public LayoutParams(int w,int h){super(w,h);} public LayoutParams(int w,int h,float wt){super(w,h);} }
public int getOrientation(){return 0;} public int getGravity(){return 0;}
}
