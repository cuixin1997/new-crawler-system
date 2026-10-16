package android.util;

/** Only the logging method used by MirrorInterceptor; this does not emulate Android. */
public final class Log {
    public static int w(String tag, String message) { return 0; }
}
