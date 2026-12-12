package az.urlshortener.util;

/**
 * Writes a non-negative number in base 62 ({@code [0-9a-zA-Z]}). We never compress the long URL itself: we take a
 * unique numeric id and only change how it is written, so uniqueness comes from the id generator, not from here.
 *
 * <p>Length grows with the number: 62^7 ≈ 3.5 trillion values fit in 7 characters, {@link Long#MAX_VALUE} needs 11.
 */
public final class Base62 {

    static final String ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final int BASE = ALPHABET.length(); // 62

    private Base62() {
    }

    public static String encode(long n) {
        if (n < 0) {
            throw new IllegalArgumentException("Base62 encodes non-negative numbers only, got " + n);
        }
        StringBuilder s = new StringBuilder(11);
        do {
            s.append(ALPHABET.charAt((int) (n % BASE)));
            n /= BASE;
        } while (n > 0);
        return s.reverse().toString();
    }

    public static long decode(String code) {
        if (code == null || code.isEmpty()) {
            throw new IllegalArgumentException("Base62 code must not be empty");
        }
        long n = 0;
        for (int i = 0; i < code.length(); i++) {
            int digit = ALPHABET.indexOf(code.charAt(i));
            if (digit < 0) {
                throw new IllegalArgumentException("Not a Base62 character: '" + code.charAt(i) + "'");
            }
            n = Math.addExact(Math.multiplyExact(n, BASE), digit); // overflow -> ArithmeticException
        }
        return n;
    }
}
