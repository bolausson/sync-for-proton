package android.util;
/** Stand-in for unit tests, whose android.jar has no bodies: as strict as Android's for what it is asked for, and refusing the rest. */
public class Base64 {
    public static final int DEFAULT = 0, NO_PADDING = 1, NO_WRAP = 2, CRLF = 4, URL_SAFE = 8;
    public static byte[] decode(String s, int flags) {
        if ((flags & URL_SAFE) != 0) throw new UnsupportedOperationException("not in this stand-in");
        return java.util.Base64.getDecoder().decode(s.replaceAll("\\s", ""));
    }
    public static byte[] decode(byte[] s, int flags) { return decode(new String(s, java.nio.charset.StandardCharsets.US_ASCII), flags); }
    public static String encodeToString(byte[] b, int flags) {
        if (flags != NO_WRAP) throw new UnsupportedOperationException("not in this stand-in");
        return java.util.Base64.getEncoder().encodeToString(b);
    }
}
