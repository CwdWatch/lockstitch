package examples;

import java.nio.charset.StandardCharsets;

/** FNV-1a (32 and 64 bit) and MurmurHash3 x86_32. */
public final class Hashes {
    static int fnv1a32(byte[] d) {
        int h = 0x811C9DC5;
        for (byte b : d) {
            h ^= b & 0xFF;
            h *= 0x01000193;
        }
        return h;
    }

    static long fnv1a64(byte[] d) {
        long h = 0xCBF29CE484222325L;
        for (byte b : d) {
            h ^= b & 0xFF;
            h *= 0x100000001B3L;
        }
        return h;
    }

    static int murmur3(byte[] d, int seed) {
        int h = seed, n = d.length / 4;
        for (int i = 0; i < n; i++) {
            int k = (d[4 * i] & 0xFF) | (d[4 * i + 1] & 0xFF) << 8 | (d[4 * i + 2] & 0xFF) << 16 | (d[4 * i + 3] & 0xFF) << 24;
            k *= 0xCC9E2D51;
            k = Integer.rotateLeft(k, 15);
            k *= 0x1B873593;
            h ^= k;
            h = Integer.rotateLeft(h, 13);
            h = h * 5 + 0xE6546B64;
        }
        int k = 0;
        switch (d.length & 3) {
            case 3: k ^= (d[4 * n + 2] & 0xFF) << 16;
            case 2: k ^= (d[4 * n + 1] & 0xFF) << 8;
            case 1:
                k ^= d[4 * n] & 0xFF;
                k *= 0xCC9E2D51;
                k = Integer.rotateLeft(k, 15);
                k *= 0x1B873593;
                h ^= k;
            default:
        }
        h ^= d.length;
        h ^= h >>> 16;
        h *= 0x85EBCA6B;
        h ^= h >>> 13;
        h *= 0xC2B2AE35;
        h ^= h >>> 16;
        return h;
    }

    public static void main(String[] args) {
        String[] words = {"", "a", "ab", "abc", "abcd", "hello, world", "lockstitch", "The quick brown fox"};
        for (String w : words) {
            byte[] b = w.getBytes(StandardCharsets.UTF_8);
            System.out.println("'" + w + "' " + Integer.toHexString(fnv1a32(b)) + " " + Long.toHexString(fnv1a64(b))
                    + " " + Integer.toHexString(murmur3(b, 0)) + " " + Integer.toHexString(murmur3(b, 0x9747B28C)));
        }
        byte[] big = new byte[600];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 7 + (i >> 8));
        System.out.println(Integer.toHexString(murmur3(big, 42)) + " " + Long.toHexString(fnv1a64(big)));
    }
}
