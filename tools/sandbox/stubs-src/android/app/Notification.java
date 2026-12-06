package android.app;
@SuppressWarnings("all")
public class Notification  {
public static class Builder { public Builder(android.content.Context c,String ch){} public Builder setContentTitle(CharSequence t){return this;} public Builder setContentText(CharSequence t){return this;} public Builder setSmallIcon(int i){return this;} public Builder setOngoing(boolean o){return this;} public Builder setContentIntent(PendingIntent p){return this;} public Builder setForegroundServiceBehavior(int b){return this;} public Builder setCategory(String c){return this;} public Notification build(){return null;} }
public static final int FOREGROUND_SERVICE_IMMEDIATE=1; public static final String CATEGORY_SERVICE="service";
}
