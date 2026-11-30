package lockstitch.ir;

/** Word-level arithmetic over bit vectors (index 0 is the least significant bit). */
public final class Bits {
    private Bits() {}

    public static int[] constant(long value, int width) {
        int[] r = new int[width];
        for (int i = 0; i < width; i++) r[i] = (value >>> i & 1) != 0 ? Graph.TRUE : Graph.FALSE;
        return r;
    }

    public static int[] not(Graph g, int[] x) {
        int[] r = new int[x.length];
        for (int i = 0; i < r.length; i++) r[i] = g.not(x[i]);
        return r;
    }

    public static int[] and(Graph g, int[] x, int[] y) {
        int[] r = new int[x.length];
        for (int i = 0; i < r.length; i++) r[i] = g.and(x[i], y[i]);
        return r;
    }

    public static int[] or(Graph g, int[] x, int[] y) {
        int[] r = new int[x.length];
        for (int i = 0; i < r.length; i++) r[i] = g.or(x[i], y[i]);
        return r;
    }

    public static int[] xor(Graph g, int[] x, int[] y) {
        int[] r = new int[x.length];
        for (int i = 0; i < r.length; i++) r[i] = g.xor(x[i], y[i]);
        return r;
    }

    public static int[] add(Graph g, int[] x, int[] y, int carry) {
        int[] r = new int[x.length];
        for (int i = 0; i < r.length; i++) {
            int p = g.xor(x[i], y[i]);
            r[i] = g.xor(p, carry);
            carry = g.or(g.and(x[i], y[i]), g.and(carry, p));
        }
        return r;
    }

    public static int[] add(Graph g, int[] x, int[] y) { return add(g, x, y, Graph.FALSE); }

    public static int[] sub(Graph g, int[] x, int[] y) { return add(g, x, not(g, y), Graph.TRUE); }

    public static int[] neg(Graph g, int[] x) { return sub(g, constant(0, x.length), x); }

    public static int[] mul(Graph g, int[] x, int[] y) {
        int w = x.length;
        int[] acc = constant(0, w);
        for (int i = 0; i < w; i++) {
            if (y[i] == Graph.FALSE) continue;
            int[] row = new int[w];
            for (int j = 0; j < w; j++) row[j] = j < i ? Graph.FALSE : g.and(y[i], x[j - i]);
            acc = add(g, acc, row);
        }
        return acc;
    }

    public enum Shift { LEFT, LOGICAL_RIGHT, ARITHMETIC_RIGHT }

    public static int[] shift(Graph g, int[] x, int amount, Shift kind) {
        int w = x.length;
        int[] r = new int[w];
        for (int i = 0; i < w; i++) {
            int from = kind == Shift.LEFT ? i - amount : i + amount;
            if (from >= 0 && from < w) r[i] = x[from];
            else r[i] = kind == Shift.ARITHMETIC_RIGHT && from >= w ? x[w - 1] : Graph.FALSE;
        }
        return r;
    }

    /** Shift by a variable amount; only the low log2(width) bits of {@code amount} count, as on the JVM. */
    public static int[] shift(Graph g, int[] x, int[] amount, Shift kind) {
        int stages = x.length == 64 ? 6 : 5;
        int[] cur = x;
        for (int k = 0; k < stages; k++) {
            int[] moved = shift(g, cur, 1 << k, kind);
            int[] next = new int[cur.length];
            for (int i = 0; i < next.length; i++) next[i] = g.mux(amount[k], moved[i], cur[i]);
            cur = next;
        }
        return cur;
    }

    /** Sign-extend or truncate. */
    public static int[] resize(int[] x, int width) {
        int[] r = new int[width];
        for (int i = 0; i < width; i++) r[i] = i < x.length ? x[i] : x[x.length - 1];
        return r;
    }

    /** Sign-extend the low {@code bits} bits (I2B: 8, I2S: 16) or zero-extend them (I2C: 16). */
    public static int[] narrow(int[] x, int bits, boolean signed) {
        int[] r = x.clone();
        for (int i = bits; i < r.length; i++) r[i] = signed ? x[bits - 1] : Graph.FALSE;
        return r;
    }
}
