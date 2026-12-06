package android.graphics;
@SuppressWarnings("all")
public class Paint  {
public static final int ANTI_ALIAS_FLAG=1, FILTER_BITMAP_FLAG=2; public enum Style { FILL, STROKE, FILL_AND_STROKE } public enum Align { LEFT, CENTER, RIGHT }
public Paint(){} public Paint(int f){} public void setColor(int c){} public int getColor(){return 0;} public void setTextSize(float s){} public float getTextSize(){return 0;} public void setTypeface(Typeface t){} public Typeface setTypeface2(Typeface t){return null;} public void setAntiAlias(boolean a){} public void setStyle(Style s){} public void setStrokeWidth(float w){} public float measureText(String s){return 0;} public void setShadowLayer(float r,float dx,float dy,int c){} public void setAlpha(int a){} public void setTextAlign(Align a){} public void setFilterBitmap(boolean f){} public FontMetrics getFontMetrics(){return null;} public void getTextBounds(String s,int a,int b,Rect r){} public float ascent(){return 0;} public float descent(){return 0;} public void setFakeBoldText(boolean b){}
public static class FontMetrics { public float top, ascent, descent, bottom, leading; }
public boolean isAntiAlias(){return false;}
public Typeface getTypeface(){return null;} public boolean isFilterBitmap(){return false;}
}
