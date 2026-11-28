package android.util;

/**
 * JVM unit-test shadow for android.util.Base64 (delegates to java.util.Base64)
 * so crypto/IPTV provider code can run under local unit tests.
 */
public final class Base64 {
    public static final int DEFAULT = 0;
    public static final int NO_PADDING = 1;
    public static final int NO_WRAP = 2;
    public static final int URL_SAFE = 8;
    public static final int NO_CLOSE = 4;

    private Base64() {}

    private static java.util.Base64.Encoder encoder(int flags) {
        java.util.Base64.Encoder enc = (flags & URL_SAFE) != 0
                ? java.util.Base64.getUrlEncoder()
                : java.util.Base64.getEncoder();
        return (flags & NO_PADDING) != 0 ? enc.withoutPadding() : enc;
    }

    public static String encodeToString(byte[] input, int flags) {
        return encoder(flags).encodeToString(input);
    }

    public static byte[] encode(byte[] input, int flags) {
        return encodeToString(input, flags).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public static byte[] decode(String str, int flags) {
        try {
            return decoder(flags).decode(str);
        } catch (IllegalArgumentException e) {
            // Android is lenient about missing padding / whitespace.
            String cleaned = str.replaceAll("\\s", "");
            int pad = (4 - cleaned.length() % 4) % 4;
            cleaned += "====".substring(0, pad);
            try {
                return decoder(flags).decode(cleaned);
            } catch (IllegalArgumentException e2) {
                return new byte[0];
            }
        }
    }

    public static byte[] decode(byte[] input, int flags) {
        return decode(new String(input, java.nio.charset.StandardCharsets.UTF_8), flags);
    }

    private static java.util.Base64.Decoder decoder(int flags) {
        return (flags & URL_SAFE) != 0
                ? java.util.Base64.getUrlDecoder()
                : java.util.Base64.getDecoder();
    }
}
