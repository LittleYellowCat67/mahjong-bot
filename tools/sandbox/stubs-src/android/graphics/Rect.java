package android.graphics;
@SuppressWarnings("all")
public class Rect  {
public int left, top, right, bottom; public Rect(){} public Rect(int l,int t,int r,int b){} public Rect(Rect r){}
public int width(){return 0;} public int height(){return 0;} public int centerX(){return 0;} public int centerY(){return 0;} public float exactCenterX(){return 0;} public float exactCenterY(){return 0;}
public boolean contains(int x,int y){return false;} public boolean contains(Rect r){return false;} public boolean isEmpty(){return false;} public String toShortString(){return null;} public void set(int l,int t,int r,int b){} public void set(Rect r){}
public boolean intersect(Rect r){return false;} public static boolean intersects(Rect a,Rect b){return false;} public void offset(int dx,int dy){} public void inset(int dx,int dy){} public void union(Rect r){} public void setEmpty(){}
}
