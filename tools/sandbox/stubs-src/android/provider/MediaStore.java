package android.provider;
@SuppressWarnings("all")
public class MediaStore  {
public static final String VOLUME_EXTERNAL_PRIMARY="external_primary";
public static class Video { public static class Media { public static final String DISPLAY_NAME="_display_name", MIME_TYPE="mime_type", RELATIVE_PATH="relative_path", IS_PENDING="is_pending"; public static final android.net.Uri EXTERNAL_CONTENT_URI=null; public static android.net.Uri getContentUri(String v){return null;} } }
public static class Images { public static class Media { public static final String DISPLAY_NAME="_display_name", MIME_TYPE="mime_type", RELATIVE_PATH="relative_path", IS_PENDING="is_pending"; public static final android.net.Uri EXTERNAL_CONTENT_URI=null; public static android.net.Uri getContentUri(String v){return null;} } }
public static class Downloads { public static final String DISPLAY_NAME="_display_name", MIME_TYPE="mime_type", RELATIVE_PATH="relative_path", IS_PENDING="is_pending"; public static final android.net.Uri EXTERNAL_CONTENT_URI=null; public static android.net.Uri getContentUri(String v){return null;} }
public static class MediaColumns { public static final String DISPLAY_NAME="_display_name", MIME_TYPE="mime_type", RELATIVE_PATH="relative_path", IS_PENDING="is_pending", DATE_ADDED="date_added", SIZE="_size"; }
public static final String DISPLAY_NAME="_display_name", MIME_TYPE="mime_type";
}
