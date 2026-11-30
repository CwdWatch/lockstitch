package lockstitch.fixtures;

/** BitSerial fixture: variable shift counts, increments, and operands from the stack. */
public class BitVar {
    public static int shl(int a, int n) {
        return a << n;
    }

    public static int shr(int a, int n) {
        return a >> n;
    }

    public static int ushr(int a, int n) {
        return a >>> n;
    }

    public static long lshl(long a, int n) {
        return a << n;
    }

    public static long lshr(long a, int n) {
        return a >> n;
    }

    public static long lushr(long a, int n) {
        return a >>> n;
    }

    public static int countExpr(int a, int b, int c) {
        return (a + b) << (c ^ b) | (a >>> (c & 7)) - (b >> (a + c));
    }

    public static long wideMix(long a, long b, int n) {
        return ((a ^ b) << n) + (b >>> (n + 3)) - (a >> n);
    }

    public static int stackOperands(int[] values, long[] wide, int k) {
        return (values[0] << values[1]) ^ (int) (wide[0] >>> values[2]) ^ (int) (wide[1] << k) ^ (values[3] >> k);
    }

    public static int increments(int n) {
        int total = 0;
        for (int i = 0; i < (n & 15); i++) {
            total += i << (i + n);
            total -= 3;
        }
        return total;
    }

    public static long constructed(int a, int b) {
        return new java.util.concurrent.atomic.AtomicLong((long) a << b).get() + new Long(b >>> a);
    }
}
