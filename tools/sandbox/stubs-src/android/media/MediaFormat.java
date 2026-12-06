package android.media;
@SuppressWarnings("all")
public class MediaFormat  {
public static final String MIMETYPE_VIDEO_AVC="video/avc", KEY_BIT_RATE="bitrate", KEY_FRAME_RATE="frame-rate", KEY_I_FRAME_INTERVAL="i-frame-interval", KEY_COLOR_FORMAT="color-format", KEY_BITRATE_MODE="bitrate-mode", KEY_PROFILE="profile", KEY_LEVEL="level", KEY_WIDTH="width", KEY_HEIGHT="height", KEY_CAPTURE_RATE="capture-rate", KEY_MAX_INPUT_SIZE="max-input-size", KEY_REPEAT_PREVIOUS_FRAME_AFTER="repeat-previous-frame-after", KEY_PRIORITY="priority", KEY_OPERATING_RATE="operating-rate", KEY_QUALITY="quality";
public static MediaFormat createVideoFormat(String m,int w,int h){return null;} public void setInteger(String k,int v){} public void setLong(String k,long v){} public void setFloat(String k,float v){} public int getInteger(String k){return 0;} public boolean containsKey(String k){return false;} public String getString(String k){return null;}
}
