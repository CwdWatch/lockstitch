package lockstitch.fixtures;

/** Lowering fixture: arithmetic, a loop, and static calls, including int overflow. */
public class VmMath {
    public static int mix(int a, int b) {
        int x = a * 31 + b;
        x ^= x >>> 7;
        x += x << 3;
        return (x >> 2) - (b & 0xFF);
    }

    public static long sumSquares(int n) {
        long sum = 0;
        for (int i = 1; i <= n; i++) sum += (long) i * i;
        return sum;
    }

    public static int both(int a, int b) {
        return mix(a, b) + mix(b, a);
    }

    public static int fact(int n) {
        return n < 2 ? 1 : n * fact(n - 1);
    }

    public static boolean less(long a, long b) {
        return a < b;
    }

    public static int narrow(int x) {
        return (byte) x + (short) x + (char) x - x;
    }

    /** Not lowered (string concatenation); calls a lowered method through its JVM ABI. */
    public static String describe(int a) {
        return "mix=" + mix(a, 1);
    }
}
