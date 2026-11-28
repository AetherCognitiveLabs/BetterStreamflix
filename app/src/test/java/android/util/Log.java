package android.util;

/**
 * JVM unit-test shadow for android.util.Log so provider/scraper code can run
 * under `testDebugUnitTest` without "not mocked" crashes. Prints to stdout.
 */
public final class Log {
    private Log() {}

    public static int v(String tag, String msg) { System.out.println("V/" + tag + ": " + msg); return 0; }
    public static int v(String tag, String msg, Throwable tr) { System.out.println("V/" + tag + ": " + msg); tr.printStackTrace(System.out); return 0; }
    public static int d(String tag, String msg) { System.out.println("D/" + tag + ": " + msg); return 0; }
    public static int d(String tag, String msg, Throwable tr) { System.out.println("D/" + tag + ": " + msg); tr.printStackTrace(System.out); return 0; }
    public static int i(String tag, String msg) { System.out.println("I/" + tag + ": " + msg); return 0; }
    public static int i(String tag, String msg, Throwable tr) { System.out.println("I/" + tag + ": " + msg); tr.printStackTrace(System.out); return 0; }
    public static int w(String tag, String msg) { System.out.println("W/" + tag + ": " + msg); return 0; }
    public static int w(String tag, String msg, Throwable tr) { System.out.println("W/" + tag + ": " + msg); tr.printStackTrace(System.out); return 0; }
    public static int w(String tag, Throwable tr) { System.out.println("W/" + tag); tr.printStackTrace(System.out); return 0; }
    public static int e(String tag, String msg) { System.out.println("E/" + tag + ": " + msg); return 0; }
    public static int e(String tag, String msg, Throwable tr) { System.out.println("E/" + tag + ": " + msg); tr.printStackTrace(System.out); return 0; }
    public static int wtf(String tag, String msg) { System.out.println("WTF/" + tag + ": " + msg); return 0; }
    public static int wtf(String tag, String msg, Throwable tr) { System.out.println("WTF/" + tag + ": " + msg); tr.printStackTrace(System.out); return 0; }
    public static int wtf(String tag, Throwable tr) { System.out.println("WTF/" + tag); tr.printStackTrace(System.out); return 0; }
    public static boolean isLoggable(String tag, int level) { return true; }
    public static String getStackTraceString(Throwable tr) {
        java.io.StringWriter sw = new java.io.StringWriter();
        tr.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }
    public static int println(int priority, String tag, String msg) { System.out.println(tag + ": " + msg); return 0; }
}
