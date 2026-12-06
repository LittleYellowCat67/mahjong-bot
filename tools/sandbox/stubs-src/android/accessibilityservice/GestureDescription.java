package android.accessibilityservice;
@SuppressWarnings("all")
public class GestureDescription  {
public static long getMaxGestureDuration(){return 0;} public static class Builder { public Builder addStroke(StrokeDescription s){return this;} public GestureDescription build(){return null;} } public static class StrokeDescription { public StrokeDescription(android.graphics.Path p,long start,long dur){} public StrokeDescription(android.graphics.Path p,long start,long dur,boolean cont){} }
}
