package lockstitch.fixtures;

/** BitSerial fixture: multiplication and constant shifts, alone and inside chains. */
public class BitWide {
    public static int product(int a, int b) {
        return a * b;
    }

    public static int mulChain(int a, int b, int c, int d) {
        return (a + b) * c ^ d;
    }

    public static int hashLike(int a, int b) {
        return (a * 31 + b) * 0x01000193 - (a ^ b);
    }

    public static long wideProduct(long a, long b, long c) {
        return (a - b) * c + a * 3;
    }

    public static int shifts(int a, int b) {
        return (a << 3) ^ (a >> 5) ^ (b >>> 7) ^ (b << 0) + (a >> 31) + (b << 33) - (a >>> 32);
    }

    public static int shiftChain(int a, int b, int c) {
        return ((a + b) << 4 ^ c) + ((a ^ b) >>> 3) - (c >> 2);
    }

    public static long wideShifts(long a, long b) {
        return (a << 13) ^ (a >>> 7) ^ (b >> 3) + (b << 63) - (a >>> 64) + ((a + b) >> 40);
    }

    public static long mixShift(long a, int n) {
        return (a * 0x9E3779B97F4A7C15L) >>> 29 ^ (a << 5) + n;
    }
}
