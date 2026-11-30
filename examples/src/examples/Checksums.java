package examples;

/** CRC32 (table driven) and Adler32 over a fixed byte pattern. */
public final class Checksums {
    static final int[] TABLE = new int[256];

    static {
        for (int n = 0; n < 256; n++) {
            int c = n;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? 0xEDB88320 ^ (c >>> 1) : c >>> 1;
            TABLE[n] = c;
        }
    }

    static byte[] pattern(int n) {
        byte[] b = new byte[n];
        int x = 12345;
        for (int i = 0; i < n; i++) {
            x = x * 1103515245 + 12345;
            b[i] = (byte) (x >>> 16);
        }
        return b;
    }

    static int crc32(byte[] data, int len) {
        int c = ~0;
        for (int i = 0; i < len; i++) c = TABLE[(c ^ data[i]) & 0xFF] ^ (c >>> 8);
        return ~c;
    }

    static int crc32Bitwise(byte[] data, int len) {
        int c = ~0;
        for (int i = 0; i < len; i++) {
            c ^= data[i] & 0xFF;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? (c >>> 1) ^ 0xEDB88320 : c >>> 1;
        }
        return ~c;
    }

    static int adler32(byte[] data, int len) {
        int a = 1, b = 0;
        for (int i = 0; i < len; i++) {
            a = (a + (data[i] & 0xFF)) % 65521;
            b = (b + a) % 65521;
        }
        return (b << 16) | a;
    }

    public static void main(String[] args) {
        byte[] d = pattern(600);
        for (int len : new int[] {0, 1, 9, 100, 600}) {
            System.out.println(len + " crc=" + Integer.toHexString(crc32(d, len))
                    + " crcb=" + Integer.toHexString(crc32Bitwise(d, len))
                    + " adler=" + Integer.toHexString(adler32(d, len)));
        }
        java.util.zip.CRC32 ref = new java.util.zip.CRC32();
        ref.update(d, 0, 600);
        System.out.println("ref ok=" + (ref.getValue() == (crc32(d, 600) & 0xFFFFFFFFL)));
    }
}
