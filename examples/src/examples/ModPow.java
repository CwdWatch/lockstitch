package examples;

/** Modular exponentiation with long arithmetic: mulmod by double-and-add, Miller-Rabin, RSA toy. */
public final class ModPow {
    static long mulmod(long a, long b, long m) {
        long r = 0;
        a %= m;
        while (b > 0) {
            if ((b & 1) != 0) {
                r += a;
                if (r >= m) r -= m;
            }
            a <<= 1;
            if (a >= m) a -= m;
            b >>= 1;
        }
        return r;
    }

    static long powmod(long b, long e, long m) {
        long r = 1;
        b %= m;
        while (e > 0) {
            if ((e & 1) != 0) r = mulmod(r, b, m);
            b = mulmod(b, b, m);
            e >>= 1;
        }
        return r;
    }

    static boolean isPrime(long n) {
        if (n < 2) return false;
        for (long p : new long[] {2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37}) {
            if (n % p == 0) return n == p;
        }
        long d = n - 1;
        int s = 0;
        while ((d & 1) == 0) {
            d >>= 1;
            s++;
        }
        for (long a : new long[] {2, 3, 5, 7, 11, 13, 17}) {
            long x = powmod(a, d, n);
            if (x == 1 || x == n - 1) continue;
            boolean composite = true;
            for (int i = 1; i < s; i++) {
                x = mulmod(x, x, n);
                if (x == n - 1) {
                    composite = false;
                    break;
                }
            }
            if (composite) return false;
        }
        return true;
    }

    static long modInverse(long a, long m) {
        long g = m, x = 0, y = 1, aa = a;
        while (aa != 0) {
            long q = g / aa;
            long t = g - q * aa;
            g = aa;
            aa = t;
            t = x - q * y;
            x = y;
            y = t;
        }
        return ((x % m) + m) % m;
    }

    public static void main(String[] args) {
        System.out.println(powmod(2, 10000, 1000000007L));
        System.out.println(powmod(123456789L, 987654321L, 998244353L));
        System.out.println(mulmod(1L << 61, 1L << 60, (1L << 62) - 57));
        int count = 0;
        long last = 0;
        for (long n = 1000000000000L; count < 2; n++) {
            if (isPrime(n)) {
                count++;
                last = n;
                System.out.println("prime " + n);
            }
        }
        long p = 2147483647L, q = 2305843009213693951L % 4000000007L;
        long pp = 1000000007L, qq = 998244353L, n = pp * qq, phi = (pp - 1) * (qq - 1), e = 65537;
        long dd = modInverse(e, phi);
        long msg = 424242424242L % n, c = powmod(msg, e, n), back = powmod(c, dd, n);
        System.out.println("rsa " + c + " " + back + " " + (back == msg) + " " + last + " " + p + " " + q);
    }
}
