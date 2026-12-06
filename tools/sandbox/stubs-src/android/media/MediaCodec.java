package android.media;
@SuppressWarnings("all")
public class MediaCodec  {
public static final int BUFFER_FLAG_END_OF_STREAM=4, BUFFER_FLAG_CODEC_CONFIG=2, BUFFER_FLAG_KEY_FRAME=1, CONFIGURE_FLAG_ENCODE=1, INFO_TRY_AGAIN_LATER=-1, INFO_OUTPUT_FORMAT_CHANGED=-2, INFO_OUTPUT_BUFFERS_CHANGED=-3;
public static MediaCodec createEncoderByType(String t) throws java.io.IOException {return null;} public static MediaCodec createByCodecName(String n) throws java.io.IOException {return null;} public void configure(MediaFormat f, android.view.Surface s, android.media.MediaCrypto c, int fl){} public android.view.Surface createInputSurface(){return null;} public void start(){} public void stop(){} public void release(){} public void signalEndOfInputStream(){}
public int dequeueInputBuffer(long t){return 0;} public java.nio.ByteBuffer getInputBuffer(int i){return null;} public void queueInputBuffer(int i,int o,int s,long p,int f){} public int dequeueOutputBuffer(BufferInfo b,long t){return 0;} public java.nio.ByteBuffer getOutputBuffer(int i){return null;} public void releaseOutputBuffer(int i,boolean r){} public MediaFormat getOutputFormat(){return null;} public MediaCodecInfo getCodecInfo(){return null;} public String getName(){return null;} public void setParameters(android.os.Bundle b){} public MediaFormat getInputFormat(){return null;}
public static final class BufferInfo { public int offset, size, flags; public long presentationTimeUs; public void set(int o,int s,long p,int f){} }
public static class CodecException extends IllegalStateException {}
}
