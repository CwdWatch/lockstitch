package examples;

import lockstitch.Exclude;
import lockstitch.Obfuscate;

/** Mix of annotated and plain methods. */
public final class Annotated {
    @Obfuscate
    static int mix(int a, int b) {
        int h = a;
        for (int i = 0; i < 16; i++) {
            h = (h ^ (b + i)) * 0x45D9F3B;
            h ^= h >>> 15;
        }
        return h;
    }

    @Obfuscate(passes = {"vm"})
    static long vmOnly(long x) {
        long r = 0;
        for (int i = 0; i < 20; i++) r += (x >>> i) * 31 ^ i;
        return r;
    }

    @Obfuscate(passes = {"scramble", "keys"})
    static String secret() {
        return "flag{" + Integer.toString(0xC0FFEE, 36) + "-" + 0x5EED + "}";
    }

    @Exclude
    static int untouched(int x) {
        return x * 3 + 1;
    }

    static int plain(int x) {
        int s = 0;
        for (int i = 0; i < x; i++) s += i * i;
        return s;
    }

    @Obfuscate
    static final class Account {
        private long balance;

        void deposit(long v) {
            if (v <= 0) throw new IllegalArgumentException("bad amount " + v);
            balance += v;
        }

        void withdraw(long v) {
            if (v > balance) throw new IllegalStateException("insufficient " + balance + " < " + v);
            balance -= v;
        }
    }

    public static void main(String[] args) {
        System.out.println(mix(1, 2) + " " + mix(-7, 99));
        System.out.println(vmOnly(0x123456789ABCDEFL));
        System.out.println(secret());
        System.out.println(untouched(5) + " " + plain(100));
        Account a = new Account();
        a.deposit(100);
        a.withdraw(30);
        try {
            a.withdraw(500);
        } catch (IllegalStateException e) {
            System.out.println(e.getMessage());
        }
        try {
            a.deposit(-1);
        } catch (IllegalArgumentException e) {
            System.out.println(e.getMessage());
        }
        System.out.println(a.balance);
    }
}
