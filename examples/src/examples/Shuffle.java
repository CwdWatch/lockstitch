package examples;

/** xorshift64*, PCG32 and a Fisher-Yates shuffle. */
public final class Shuffle {
    static long xs = 0x2545F4914F6CDD1DL;

    static long xorshift() {
        xs ^= xs >>> 12;
        xs ^= xs << 25;
        xs ^= xs >>> 27;
        return xs * 0x2545F4914F6CDD1DL;
    }

    static final class Pcg {
        long state = 0x853C49E6748FEA9BL;
        final long inc = 0xDA3E39CB94B95BDBL;

        int next() {
            long old = state;
            state = old * 6364136223846793005L + inc;
            int xorshifted = (int) (((old >>> 18) ^ old) >>> 27);
            int rot = (int) (old >>> 59);
            return (xorshifted >>> rot) | (xorshifted << ((-rot) & 31));
        }

        int bounded(int bound) {
            int threshold = -bound % bound;
            while (true) {
                int r = next();
                if (Integer.compareUnsigned(r, threshold) >= 0) return Integer.remainderUnsigned(r, bound);
            }
        }
    }

    static void shuffle(int[] a, Pcg rng) {
        for (int i = a.length - 1; i > 0; i--) {
            int j = rng.bounded(i + 1);
            int t = a[i];
            a[i] = a[j];
            a[j] = t;
        }
    }

    static long checksum(int[] a) {
        long h = 17;
        for (int i = 0; i < a.length; i++) h = h * 1000003 + a[i] * (i + 1);
        return h;
    }

    public static void main(String[] args) {
        for (int i = 0; i < 3; i++) System.out.println("xs " + Long.toHexString(xorshift()));
        Pcg p = new Pcg();
        for (int i = 0; i < 3; i++) System.out.println("pcg " + Integer.toHexString(p.next()));
        int[] deck = new int[52];
        for (int i = 0; i < 52; i++) deck[i] = i;
        shuffle(deck, p);
        System.out.println(java.util.Arrays.toString(deck));
        int[] counts = new int[10];
        for (int i = 0; i < 300; i++) counts[p.bounded(10)]++;
        System.out.println(java.util.Arrays.toString(counts));
        int[] big = new int[100];
        for (int i = 0; i < big.length; i++) big[i] = i;
        for (int r = 0; r < 3; r++) shuffle(big, p);
        System.out.println(checksum(big));
    }
}
