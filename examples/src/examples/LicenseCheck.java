package examples;

/** CTF-style license checker: check(long key) mixes branches, loops and constants. */
public final class LicenseCheck {
    static boolean check(long key) {
        if ((key >>> 56) != 0x4C) return false;
        int a = (int) (key >>> 32) & 0xFFFFFF;
        int b = (int) key;
        int sum = 0;
        for (int i = 0; i < 24; i += 3) sum += (a >> i) & 7;
        if (sum != 27) return false;
        int h = 0x1505;
        for (int i = 0; i < 4; i++) h = h * 33 + ((b >>> (8 * i)) & 0xFF);
        if ((h & 0xFFF) != 0x5A7) return false;
        return Integer.bitCount(b) == 13 && (a ^ b) % 7 == 3;
    }

    /** Searches the low bits for a valid key given fixed upper parts. */
    static long find(long prefix, int limit) {
        for (int i = 0; i < limit; i++) {
            long k = prefix | (i & 0xFFFFFFFFL);
            if (check(k)) return k;
        }
        return -1;
    }

    static String describe(long key) {
        try {
            if (key < 0) throw new IllegalArgumentException("negative");
            return check(key) ? "valid" : "invalid";
        } catch (IllegalArgumentException e) {
            return "error:" + e.getMessage();
        }
    }

    public static void main(String[] args) {
        int found = 0;
        long first = -1;
        for (long hi = 0; hi < 4; hi++) {
            long prefix = (0x4CL << 56) | (hi * 0x041041L << 32);
            for (int i = 0; i < 2000; i++) {
                long k = prefix | ((i * 2654435761L) & 0xFFFFFFFFL);
                if (check(k)) {
                    found++;
                    if (first < 0) first = k;
                }
            }
        }
        System.out.println("found " + found + " first " + Long.toHexString(first));
        System.out.println(describe(first) + " " + describe(first + 1) + " " + describe(-5));
        System.out.println(find(0x4C00000000000000L, 1 << 12));
    }
}
