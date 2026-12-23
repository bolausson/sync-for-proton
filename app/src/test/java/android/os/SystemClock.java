package android.os;
/** Stand-in for unit tests, whose android.jar has no bodies. */
public final class SystemClock {
    public static long elapsedRealtime() { return System.nanoTime() / 1000000L; }
    public static long uptimeMillis() { return System.nanoTime() / 1000000L; }
}
