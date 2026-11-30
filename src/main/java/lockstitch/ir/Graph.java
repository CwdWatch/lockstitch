package lockstitch.ir;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * A hash-consed DAG of single-bit nodes. Children always have smaller ids than their
 * parents. Nodes 0 and 1 are the constants false and true.
 */
public final class Graph {
    public enum Op { CONST, INPUT, NOT, AND, OR, XOR }

    public static final int FALSE = 0;
    public static final int TRUE = 1;

    private Op[] op = new Op[64];
    private int[] a = new int[64];
    private int[] b = new int[64];
    private int size;
    private final Map<Long, Integer> table = new HashMap<>();
    private final Map<Long, Integer> xors = new HashMap<>();
    private final Random style;
    private final int fixedForm;

    /** With a non-null style source, XOR gates are randomly rewritten into AND/OR/NOT forms. */
    public Graph(Random style) {
        this(style, -1);
    }

    /** Every XOR gate uses the same form (0 plain, 1 and/or/not, 2 sum of products), so equal-shaped gates stay aligned. */
    public static Graph uniform(int form) {
        return new Graph(new Random(0), form);
    }

    private Graph(Random style, int fixedForm) {
        this.style = style;
        this.fixedForm = fixedForm;
        add(Op.CONST, 0, 0);
        add(Op.CONST, 1, 0);
    }

    public int size() { return size; }
    public Op op(int n) { return op[n]; }
    public int left(int n) { return a[n]; }
    public int right(int n) { return b[n]; }
    /** Id of the input bit carried by an INPUT node. */
    public int inputId(int n) { return a[n]; }

    private static long key(Op o, int x, int y) {
        return ((long) o.ordinal() << 58) | ((long) x << 29) | y;
    }

    private int add(Op o, int x, int y) {
        if (size == op.length) {
            op = Arrays.copyOf(op, size * 2);
            a = Arrays.copyOf(a, size * 2);
            b = Arrays.copyOf(b, size * 2);
        }
        op[size] = o;
        a[size] = x;
        b[size] = y;
        return size++;
    }

    private int cons(Op o, int x, int y) {
        return table.computeIfAbsent(key(o, x, y), k -> add(o, x, y));
    }

    public int input(int id) { return cons(Op.INPUT, id, 0); }

    public int not(int x) {
        if (x <= TRUE) return 1 - x;
        if (op[x] == Op.NOT) return a[x];
        return cons(Op.NOT, x, 0);
    }

    private boolean complement(int x, int y) {
        return (op[x] == Op.NOT && a[x] == y) || (op[y] == Op.NOT && a[y] == x);
    }

    public int and(int x, int y) {
        if (x == FALSE || y == FALSE) return FALSE;
        if (x == TRUE) return y;
        if (y == TRUE) return x;
        if (x == y) return x;
        if (complement(x, y)) return FALSE;
        return x < y ? cons(Op.AND, x, y) : cons(Op.AND, y, x);
    }

    public int or(int x, int y) {
        if (x == TRUE || y == TRUE) return TRUE;
        if (x == FALSE) return y;
        if (y == FALSE) return x;
        if (x == y) return x;
        if (complement(x, y)) return TRUE;
        return x < y ? cons(Op.OR, x, y) : cons(Op.OR, y, x);
    }

    public int xor(int x, int y) {
        if (x == y) return FALSE;
        if (x == FALSE) return y;
        if (y == FALSE) return x;
        if (x == TRUE) return not(y);
        if (y == TRUE) return not(x);
        if (complement(x, y)) return TRUE;
        if (x > y) { int t = x; x = y; y = t; }
        if (style == null) return cons(Op.XOR, x, y);
        Long k = key(Op.XOR, x, y);
        Integer known = xors.get(k);
        if (known != null) return known;
        int r = switch (fixedForm >= 0 ? fixedForm : style.nextInt(4)) {
            case 0, 1 -> cons(Op.XOR, x, y);
            case 2 -> and(or(x, y), not(and(x, y)));
            default -> or(and(x, not(y)), and(not(x), y));
        };
        xors.put(k, r);
        return r;
    }

    public int mux(int s, int whenTrue, int whenFalse) {
        if (whenTrue == whenFalse) return whenTrue;
        return or(and(s, whenTrue), and(not(s), whenFalse));
    }

    /** Evaluates every node; {@code inputs[id]} is the value of input bit {@code id}. */
    public boolean[] eval(boolean[] inputs) {
        boolean[] v = new boolean[size];
        for (int n = 0; n < size; n++) {
            v[n] = switch (op[n]) {
                case CONST -> a[n] == 1;
                case INPUT -> inputs[a[n]];
                case NOT -> !v[a[n]];
                case AND -> v[a[n]] & v[b[n]];
                case OR -> v[a[n]] | v[b[n]];
                case XOR -> v[a[n]] ^ v[b[n]];
            };
        }
        return v;
    }
}
