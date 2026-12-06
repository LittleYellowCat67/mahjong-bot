package android.content;
@SuppressWarnings("all")
public abstract class ContentResolver  {
public android.net.Uri insert(android.net.Uri u, ContentValues v){return null;} public int update(android.net.Uri u, ContentValues v,String w,String[] a){return 0;} public int delete(android.net.Uri u,String w,String[] a){return 0;} public java.io.OutputStream openOutputStream(android.net.Uri u){return null;} public java.io.OutputStream openOutputStream(android.net.Uri u,String m){return null;} public java.io.InputStream openInputStream(android.net.Uri u){return null;} public android.os.ParcelFileDescriptor openFileDescriptor(android.net.Uri u,String m){return null;}
}
