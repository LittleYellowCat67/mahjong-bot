package android.media;
@SuppressWarnings("all")
public abstract class Image implements AutoCloseable {
public abstract Plane[] getPlanes(); public abstract int getWidth(); public abstract int getHeight(); public abstract void close(); public abstract long getTimestamp(); public android.hardware.HardwareBuffer getHardwareBuffer(){return null;}
public static abstract class Plane { public abstract java.nio.ByteBuffer getBuffer(); public abstract int getPixelStride(); public abstract int getRowStride(); }
}
