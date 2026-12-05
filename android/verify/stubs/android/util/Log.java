package android.util;

/** JVM stub for android.util.Log, used only by the verify harness (kotlinc compile check). */
public final class Log {
    private Log() {}

    public static int v(String tag, String msg) { return println(tag, "V", msg); }
    public static int d(String tag, String msg) { return println(tag, "D", msg); }
    public static int i(String tag, String msg) { return println(tag, "I", msg); }
    public static int w(String tag, String msg) { return println(tag, "W", msg); }
    public static int e(String tag, String msg) { return println(tag, "E", msg); }
    public static int v(String tag, String msg, Throwable tr) { return println(tag, "V", msg + " " + tr); }
    public static int d(String tag, String msg, Throwable tr) { return println(tag, "D", msg + " " + tr); }
    public static int i(String tag, String msg, Throwable tr) { return println(tag, "I", msg + " " + tr); }
    public static int w(String tag, String msg, Throwable tr) { return println(tag, "W", msg + " " + tr); }
    public static int e(String tag, String msg, Throwable tr) { return println(tag, "E", msg + " " + tr); }

    private static int println(String tag, String level, String msg) {
        System.err.println("[" + level + "/" + tag + "] " + msg);
        return 0;
    }
}
