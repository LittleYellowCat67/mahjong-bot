package android.graphics;
@SuppressWarnings("all")
public class Canvas  {
public Canvas(){} public Canvas(Bitmap b){} public void drawBitmap(Bitmap b,float x,float y,Paint p){} public void drawBitmap(Bitmap b,Rect s,Rect d,Paint p){} public void drawBitmap(Bitmap b,Rect s,RectF d,Paint p){} public void drawRect(float l,float t,float r,float b,Paint p){} public void drawRect(Rect r,Paint p){} public void drawRect(RectF r,Paint p){}
public void drawRoundRect(RectF r,float rx,float ry,Paint p){} public void drawRoundRect(float l,float t,float r,float b,float rx,float ry,Paint p){} public void drawText(String s,float x,float y,Paint p){} public void drawColor(int c){} public void drawLine(float a,float b,float c,float d,Paint p){} public void drawCircle(float x,float y,float r,Paint p){} public void drawPath(Path p,Paint q){} public void setBitmap(Bitmap b){} public int save(){return 0;} public void restore(){} public void translate(float x,float y){} public void scale(float x,float y){} public void drawARGB(int a,int r,int g,int b){} public void clipRect(Rect r){} public int getWidth(){return 0;} public int getHeight(){return 0;}
}
