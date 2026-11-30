package lockstitch.fixtures;

/** Branches, switches, loops, handlers, wide values and constructors for key-flow and MBA tests. */
public class FlowMix {
    public final int v;

    public FlowMix(int v) {
        this.v = v * 3 + 1;
    }

    public static int classify(int x) {
        if (x < -1000) return x ^ 0x5A5A;
        else if (x < 0) return x * 7 + 12345;
        else if (x == 0) return 99;
        else if (x < 1000) return x - 17;
        return x + 1000000;
    }

    public static int dispatch(int x) {
        int r = 5;
        switch (x & 7) {
            case 0: r += 11;
            case 1: r ^= 0x1234; break;
            case 2: r -= 77; break;
            case 5: r |= 0x40000; break;
            default: r = ~r;
        }
        switch (x) {
            case 1: return r + 100;
            case 1000: return r - 100;
            case -50000: return r * 2;
            default: return r;
        }
    }

    public static long loop(int n, long seed) {
        long acc = seed;
        for (int i = 0; i < (n & 63); i++) {
            for (int j = 0; j < 3; j++) {
                acc += (acc << 5) ^ (i * 31 + j);
                if ((acc & 1) == 0) acc -= 0x123456789L;
                else acc |= 0x10000000000L;
            }
        }
        return acc & 0x7FFFFFFFFFFFFFFFL;
    }

    public static int guarded(int a, int b) {
        int r = 1;
        try {
            r = a / b;
            int[] arr = new int[4];
            arr[a & 7] = r;
            r += arr[0] + 9;
        } catch (ArithmeticException e) {
            r = -7 + a;
        } catch (ArrayIndexOutOfBoundsException e) {
            r = 31337 ^ b;
        }
        return r;
    }

    public static long bits(long a, long b) {
        int lo = (int) a, hi = (int) (b >> 7);
        long x = (a + b) ^ (a - b);
        x = (x & 0xFF00FF00L) | (b ^ 0x0F0F0F0FL);
        int y = (lo + hi) - (lo & hi) + (lo | 0x7F) - (hi ^ 0x55AA);
        return x + y;
    }

    public static int viaCtor(int x) {
        return new FlowMix(x > 0 ? 3 : x < -5 ? 4 : 5).v + (x & 1);
    }
}
