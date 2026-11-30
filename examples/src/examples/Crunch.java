package examples;

/** Collatz lengths and a prime sieve. */
public final class Crunch {
    static int collatz(long n) {
        int steps = 0;
        while (n != 1) {
            n = (n & 1) == 0 ? n >> 1 : 3 * n + 1;
            steps++;
        }
        return steps;
    }

    static int sieve(int limit) {
        boolean[] comp = new boolean[limit + 1];
        int count = 0;
        for (int i = 2; i <= limit; i++) {
            if (!comp[i]) {
                count++;
                for (long j = (long) i * i; j <= limit; j += i) comp[(int) j] = true;
            }
        }
        return count;
    }

    static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return a;
    }

    static int popcountSum(int n) {
        int s = 0;
        for (int i = 0; i < n; i++) {
            int v = i;
            while (v != 0) {
                v &= v - 1;
                s++;
            }
        }
        return s;
    }

    public static void main(String[] args) {
        int best = 0, arg = 0;
        for (int i = 1; i < 150; i++) {
            int c = collatz(i);
            if (c > best) {
                best = c;
                arg = i;
            }
        }
        System.out.println("collatz " + arg + " " + best);
        System.out.println("primes " + sieve(3000));
        long g = 0;
        for (int i = 1; i < 20; i++) for (int j = 1; j < 20; j++) g += gcd(i * 7, j * 11);
        System.out.println("gcd " + g);
        System.out.println("pop " + popcountSum(1000));
    }
}
