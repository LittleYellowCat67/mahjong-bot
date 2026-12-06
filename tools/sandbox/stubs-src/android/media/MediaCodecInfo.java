package android.media;
@SuppressWarnings("all")
public class MediaCodecInfo  {
public String getName(){return null;} public boolean isEncoder(){return false;} public String[] getSupportedTypes(){return null;} public CodecCapabilities getCapabilitiesForType(String t){return null;} public boolean isHardwareAccelerated(){return false;}
public static final class CodecCapabilities { public static final int COLOR_FormatSurface=0x7F000789, COLOR_FormatYUV420Flexible=0x7F420888; public int[] colorFormats; public VideoCapabilities getVideoCapabilities(){return null;} public EncoderCapabilities getEncoderCapabilities(){return null;} }
public static final class VideoCapabilities { public boolean isSizeSupported(int w,int h){return false;} public android.util.Range<Integer> getSupportedWidths(){return null;} public android.util.Range<Integer> getSupportedHeights(){return null;} public android.util.Range<Integer> getBitrateRange(){return null;} public int getWidthAlignment(){return 0;} public int getHeightAlignment(){return 0;} public android.util.Range<Integer> getSupportedHeightsFor(int w){return null;} public android.util.Range<Integer> getSupportedWidthsFor(int h){return null;} public boolean areSizeAndRateSupported(int w,int h,double r){return false;} }
public static final class EncoderCapabilities { public static final int BITRATE_MODE_CBR=2, BITRATE_MODE_VBR=1, BITRATE_MODE_CQ=0; public boolean isBitrateModeSupported(int m){return false;} }
public static final class CodecProfileLevel { public static final int AVCProfileHigh=8, AVCProfileBaseline=1, AVCProfileMain=2, AVCLevel4=0x800, AVCLevel41=0x1000, AVCLevel42=0x2000; }
}
