package android.view;
@SuppressWarnings("all")
public class Display  {
public static final int DEFAULT_DISPLAY=0; public void getRealMetrics(android.util.DisplayMetrics m){} public void getMetrics(android.util.DisplayMetrics m){} public void getRealSize(android.graphics.Point p){} public int getRotation(){return 0;} public int getDisplayId(){return 0;} public float getRefreshRate(){return 60;} public Mode getMode(){return null;} public static final class Mode { public int getPhysicalWidth(){return 0;} public int getPhysicalHeight(){return 0;} public float getRefreshRate(){return 60;} } public int getWidth(){return 0;} public int getHeight(){return 0;}
}
