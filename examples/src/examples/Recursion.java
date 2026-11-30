package examples;

import java.util.HashMap;
import java.util.Map;

/** Ackermann with small inputs, fib (naive and memoised), Hanoi, n-queens. */
public final class Recursion {
    static int ack(int m, int n) {
        if (m == 0) return n + 1;
        if (n == 0) return ack(m - 1, 1);
        return ack(m - 1, ack(m, n - 1));
    }

    static int fib(int n) {
        return n < 2 ? n : fib(n - 1) + fib(n - 2);
    }

    static final Map<Integer, Long> MEMO = new HashMap<>();

    static long fibMemo(int n) {
        if (n < 2) return n;
        Long c = MEMO.get(n);
        if (c != null) return c;
        long v = fibMemo(n - 1) + fibMemo(n - 2);
        MEMO.put(n, v);
        return v;
    }

    static long hanoi(int n, int from, int to, int via) {
        if (n == 0) return 0;
        return hanoi(n - 1, from, via, to) + 1 + hanoi(n - 1, via, to, from);
    }

    static int queens(int n, int row, int cols, int d1, int d2) {
        if (row == n) return 1;
        int count = 0;
        for (int c = 0; c < n; c++) {
            int a = 1 << c, b = 1 << (row + c), d = 1 << (row - c + n);
            if ((cols & a) != 0 || (d1 & b) != 0 || (d2 & d) != 0) continue;
            count += queens(n, row + 1, cols | a, d1 | b, d2 | d);
        }
        return count;
    }

    static int depth(int n) {
        return n == 0 ? 0 : 1 + depth(n - 1);
    }

    public static void main(String[] args) {
        System.out.println("ack " + ack(2, 3) + " " + ack(3, 3) + " " + ack(3, 4));
        System.out.println("fib " + fib(16) + " " + fibMemo(80));
        System.out.println("hanoi " + hanoi(10, 0, 2, 1));
        System.out.println("queens " + queens(7, 0, 0, 0, 0));
        System.out.println("depth " + depth(300));
    }
}
