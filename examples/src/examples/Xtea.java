package examples;

/** XTEA with a block encrypt/decrypt round trip and CBC-ish chaining over a message. */
public final class Xtea {
    static void encrypt(int[] v, int[] k) {
        int v0 = v[0], v1 = v[1], sum = 0, delta = 0x9E3779B9;
        for (int i = 0; i < 32; i++) {
            v0 += (((v1 << 4) ^ (v1 >>> 5)) + v1) ^ (sum + k[sum & 3]);
            sum += delta;
            v1 += (((v0 << 4) ^ (v0 >>> 5)) + v0) ^ (sum + k[(sum >>> 11) & 3]);
        }
        v[0] = v0;
        v[1] = v1;
    }

    static void decrypt(int[] v, int[] k) {
        int v0 = v[0], v1 = v[1], delta = 0x9E3779B9, sum = delta * 32;
        for (int i = 0; i < 32; i++) {
            v1 -= (((v0 << 4) ^ (v0 >>> 5)) + v0) ^ (sum + k[(sum >>> 11) & 3]);
            sum -= delta;
            v0 -= (((v1 << 4) ^ (v1 >>> 5)) + v1) ^ (sum + k[sum & 3]);
        }
        v[0] = v0;
        v[1] = v1;
    }

    static int[] pack(String s) {
        int[] r = new int[(s.length() + 3) / 4 * 2 / 2 + 1];
        for (int i = 0; i < s.length(); i++) r[i >> 2] |= (s.charAt(i) & 0xFF) << ((i & 3) * 8);
        return r;
    }

    static void cbc(int[] data, int[] key, boolean enc) {
        int p0 = 0x01234567, p1 = 0x89ABCDEF;
        int[] blk = new int[2];
        for (int i = 0; i + 1 < data.length; i += 2) {
            if (enc) {
                blk[0] = data[i] ^ p0;
                blk[1] = data[i + 1] ^ p1;
                encrypt(blk, key);
                p0 = data[i] = blk[0];
                p1 = data[i + 1] = blk[1];
            } else {
                int c0 = data[i], c1 = data[i + 1];
                blk[0] = c0;
                blk[1] = c1;
                decrypt(blk, key);
                data[i] = blk[0] ^ p0;
                data[i + 1] = blk[1] ^ p1;
                p0 = c0;
                p1 = c1;
            }
        }
    }

    public static void main(String[] args) {
        int[] key = {0x0F1E2D3C, 0x4B5A6978, 0x8796A5B4, 0xC3D2E1F0};
        int[] v = {0xDEADBEEF, 0x0BADF00D};
        encrypt(v, key);
        System.out.println(Integer.toHexString(v[0]) + " " + Integer.toHexString(v[1]));
        decrypt(v, key);
        System.out.println(Integer.toHexString(v[0]) + " " + Integer.toHexString(v[1]));
        int[] msg = pack("The quick brown fox jumps over the lazy dog, twice: the quick brown fox.");
        int[] copy = msg.clone();
        cbc(msg, key, true);
        long h = 0;
        for (int x : msg) h = h * 31 + x;
        System.out.println("cipher hash " + Long.toHexString(h));
        cbc(msg, key, false);
        System.out.println("roundtrip " + java.util.Arrays.equals(msg, copy));
    }
}
