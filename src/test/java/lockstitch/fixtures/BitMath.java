package lockstitch.fixtures;

/** BitSerial fixture: expression chains, mixed widths, values under the chain, handlers, a constructor. */
public class BitMath {
    private final int base;

    public BitMath(int a, int b) {
        this.base = (a + b) ^ 0x5bd1e995;
    }

    public int base() {
        return base;
    }

    public static int chain(int a, int b, int c, int d) {
        return (a + b) ^ c - d;
    }

    public static int single(int a, int b) {
        return a - b;
    }

    public static int bitwise(int a, int b, int c) {
        return (a & b) | (c ^ 0x0F0F0F0F) & ~a;
    }

    public static int negate(int a, int b) {
        return -(a + 7) + -b - (a & 255);
    }

    public static long wide(long a, long b, long c) {
        return (a + b) - (c ^ 0x123456789ABCDEFL) + -a;
    }

    public static long bitwiseWide(long a, long b) {
        return (a | b) & ~(a ^ b) ^ 12345678901234L;
    }

    /** Values below the chain on the stack, and a reference in a local. */
    public static String below(String s, int a, int b) {
        return s + ((a + b) - (a ^ b)) + s.length();
    }

    public static int loop(int n, int seed) {
        int x = seed;
        for (int i = 0; i < n; i++) {
            x = (x + i) ^ (x - 3 * i);
            x += i;
        }
        return x;
    }

    public static int guarded(int a, int b) {
        try {
            return (a + b) / (a - b) + (b ^ a);
        } catch (ArithmeticException e) {
            return a - b - 1;
        }
    }

    public static int branches(int a, int b) {
        int r = a < b ? a - b : b + a;
        return (r ^ a) + (r & b);
    }

    public static int mixedWidths(int a, long b) {
        return a + (int) (b - a) + (int) (b ^ a);
    }
}
