package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;
import java.util.TreeMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Mixed boolean-arithmetic expressions. A linear identity is found by taking the null space of the
 * truth tables of random bitwise functions: if the weighted sum of the truth tables equals the
 * table of the target, then the identity holds for every bit position and therefore modulo any 2^n.
 */
public final class Mba {
    private Mba() {}

    enum Kind { ADD, SUB, XOR, AND, OR }

    interface Loader {
        /** Push variable {@code index}, as a long when {@code wide}. */
        void load(InsnList out, int index, boolean wide);
    }

    sealed interface Expr permits Var, Const, Bin {
        long eval(long[] vars);

        void emit(InsnList out, boolean wide, Loader loader);

        Expr subst(Expr[] map);

        /** Stack slots needed to evaluate the expression, leaves counting one value. */
        int depth();
    }

    record Var(int index) implements Expr {
        public long eval(long[] vars) { return vars[index]; }
        public void emit(InsnList out, boolean wide, Loader loader) { loader.load(out, index, wide); }
        public Expr subst(Expr[] map) { return map[index]; }
        public int depth() { return 1; }
    }

    record Const(long value) implements Expr {
        public long eval(long[] vars) { return value; }
        public void emit(InsnList out, boolean wide, Loader loader) { push(out, value, wide); }
        public Expr subst(Expr[] map) { return this; }
        public int depth() { return 1; }
    }

    /** op is one of + - * &amp; | ^ */
    record Bin(char op, Expr left, Expr right) implements Expr {
        public long eval(long[] vars) {
            long a = left.eval(vars), b = right.eval(vars);
            return switch (op) {
                case '+' -> a + b;
                case '-' -> a - b;
                case '*' -> a * b;
                case '&' -> a & b;
                case '|' -> a | b;
                default -> a ^ b;
            };
        }

        public void emit(InsnList out, boolean wide, Loader loader) {
            left.emit(out, wide, loader);
            right.emit(out, wide, loader);
            int base = switch (op) {
                case '+' -> IADD;
                case '-' -> ISUB;
                case '*' -> IMUL;
                case '&' -> IAND;
                case '|' -> IOR;
                default -> IXOR;
            };
            out.add(new InsnNode(wide ? base + 1 : base)); // the L variants follow the I variants
        }

        public Expr subst(Expr[] map) { return new Bin(op, left.subst(map), right.subst(map)); }
        public int depth() { return Math.max(left.depth(), 1 + right.depth()); }
    }

    /** Evaluates every subtree that holds no variable. */
    static Expr fold(Expr e) {
        if (!(e instanceof Bin b)) return e;
        Expr l = fold(b.left()), r = fold(b.right());
        Expr folded = new Bin(b.op(), l, r);
        return l instanceof Const && r instanceof Const ? new Const(folded.eval(null)) : folded;
    }

    static Expr not(Expr e) { return new Bin('^', e, new Const(-1)); }

    static void push(InsnList out, long value, boolean wide) {
        if (wide) {
            if (value == 0 || value == 1) out.add(new InsnNode(LCONST_0 + (int) value));
            else out.add(new LdcInsnNode(value));
        } else {
            int v = (int) value;
            if (v >= -1 && v <= 5) out.add(new InsnNode(ICONST_0 + v));
            else if (v == (byte) v) out.add(new IntInsnNode(BIPUSH, v));
            else if (v == (short) v) out.add(new IntInsnNode(SIPUSH, v));
            else out.add(new LdcInsnNode(v));
        }
    }

    // ---- linear identities -------------------------------------------------------------

    /** An expression over Var(0) = x, Var(1) = y and optionally more variables equal to x op y. */
    static Expr linear(Kind kind, int vars, Random rng, int minTerms, int maxTerms) {
        int rows = 1 << vars;
        int[] target = new int[rows];
        for (int r = 0; r < rows; r++) {
            int x = r & 1, y = (r >> 1) & 1;
            target[r] = switch (kind) {
                case ADD -> x + y;
                case SUB -> x - y;
                case XOR -> x ^ y;
                case AND -> x & y;
                case OR -> x | y;
            };
        }
        for (int attempt = 0; attempt < 400; attempt++) {
            int extra = minTerms + 1 + attempt % 6;
            List<Expr> exprs = new ArrayList<>();
            List<int[]> tables = new ArrayList<>();
            tables.add(target);
            exprs.add(null);
            for (int guard = 0; exprs.size() <= extra && guard < 100; guard++) {
                Expr e = randomBitwise(vars, rng, 1 + rng.nextInt(3));
                int[] t = table(e, vars);
                boolean zero = true, seen = false;
                for (int v : t) zero &= v == 0;
                for (int[] other : tables) seen |= java.util.Arrays.equals(other, t);
                if (!zero && !seen) {
                    tables.add(t);
                    exprs.add(e);
                }
            }
            List<long[]> basis = nullspace(tables, rows);
            for (int tries = 0; tries < 60 && !basis.isEmpty(); tries++) {
                long[] v = new long[tables.size()];
                for (long[] b : basis) {
                    long k = rng.nextInt(5) - 2;
                    for (int i = 0; i < v.length; i++) v[i] += k * b[i];
                }
                if (Math.abs(v[0]) != 1) continue;
                int terms = 0;
                boolean small = true;
                for (int i = 1; i < v.length; i++) {
                    if (v[i] != 0) terms++;
                    small &= Math.abs(v[i]) <= 8;
                }
                if (!small || terms < minTerms || terms > maxTerms) continue;
                return combine(exprs, v, rng);
            }
        }
        return switch (kind) { // not reached in practice
            case ADD -> new Bin('+', new Var(0), new Var(1));
            case SUB -> new Bin('-', new Var(0), new Var(1));
            case XOR -> new Bin('^', new Var(0), new Var(1));
            case AND -> new Bin('&', new Var(0), new Var(1));
            case OR -> new Bin('|', new Var(0), new Var(1));
        };
    }

    /** target = -v0 * sum(v_i * column_i) because sum(v_i * column_i) = 0 with v0 = +-1. */
    private static Expr combine(List<Expr> exprs, long[] v, Random rng) {
        List<Integer> order = new ArrayList<>();
        for (int i = 1; i < v.length; i++) if (v[i] != 0) order.add(i);
        Collections.shuffle(order, rng);
        Expr sum = null;
        for (int i : order) {
            long c = -v[0] * v[i];
            Expr term = Math.abs(c) == 1 ? exprs.get(i) : new Bin('*', new Const(Math.abs(c)), exprs.get(i));
            if (sum == null) {
                sum = c < 0 ? new Bin('-', new Const(0), term) : term;
            } else {
                sum = new Bin(c < 0 ? '-' : '+', sum, term);
            }
        }
        return sum;
    }

    private static Expr randomBitwise(int vars, Random rng, int depth) {
        if (depth == 0 || rng.nextInt(5) == 0) {
            Expr leaf = new Var(rng.nextInt(vars));
            return rng.nextInt(3) == 0 ? not(leaf) : leaf;
        }
        char op = "&|^".charAt(rng.nextInt(3));
        Expr e = new Bin(op, randomBitwise(vars, rng, depth - 1), randomBitwise(vars, rng, depth - 1));
        return rng.nextInt(3) == 0 ? not(e) : e;
    }

    private static int[] table(Expr e, int vars) {
        int rows = 1 << vars;
        int[] t = new int[rows];
        long[] values = new long[vars];
        for (int r = 0; r < rows; r++) {
            for (int i = 0; i < vars; i++) values[i] = (r >> i) & 1;
            t[r] = (int) (e.eval(values) & 1);
        }
        return t;
    }

    /** Integer basis of {v : sum v_j * column_j = 0}. Exact rational elimination on a tiny matrix. */
    static List<long[]> nullspace(List<int[]> columns, int rows) {
        int m = columns.size();
        long[][] num = new long[rows][m], den = new long[rows][m];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < m; c++) {
                num[r][c] = columns.get(c)[r];
                den[r][c] = 1;
            }
        }
        List<Integer> pivots = new ArrayList<>();
        int row = 0;
        for (int col = 0; col < m && row < rows; col++) {
            int p = -1;
            for (int r = row; r < rows; r++) if (num[r][col] != 0) { p = r; break; }
            if (p < 0) continue;
            long[] tn = num[p], td = den[p];
            num[p] = num[row]; den[p] = den[row]; num[row] = tn; den[row] = td;
            long pn = num[row][col], pd = den[row][col];
            for (int c = 0; c < m; c++) reduce(num[row], den[row], c, num[row][c] * pd, den[row][c] * pn);
            for (int r = 0; r < rows; r++) {
                if (r == row || num[r][col] == 0) continue;
                long fn = num[r][col], fd = den[r][col];
                for (int c = 0; c < m; c++) {
                    // a[r][c] -= f * a[row][c]
                    long n = num[r][c] * (fd * den[row][c]) - fn * num[row][c] * den[r][c];
                    long d = den[r][c] * fd * den[row][c];
                    reduce(num[r], den[r], c, n, d);
                }
            }
            pivots.add(col);
            row++;
        }
        List<long[]> basis = new ArrayList<>();
        for (int free = 0; free < m; free++) {
            if (pivots.contains(free)) continue;
            long[] vn = new long[m], vd = new long[m];
            java.util.Arrays.fill(vd, 1);
            vn[free] = 1;
            for (int i = 0; i < pivots.size(); i++) {
                vn[pivots.get(i)] = -num[i][free];
                vd[pivots.get(i)] = den[i][free];
            }
            long lcm = 1;
            for (long d : vd) lcm = lcm / gcd(lcm, d) * d;
            long[] v = new long[m];
            for (int i = 0; i < m; i++) v[i] = vn[i] * (lcm / vd[i]);
            basis.add(v);
        }
        return basis;
    }

    private static void reduce(long[] num, long[] den, int c, long n, long d) {
        if (d < 0) { n = -n; d = -d; }
        long g = gcd(Math.abs(n), d);
        num[c] = g == 0 ? 0 : n / g;
        den[c] = g == 0 ? 1 : d / g;
    }

    private static long gcd(long a, long b) {
        while (b != 0) { long t = a % b; a = b; b = t; }
        return a == 0 ? 1 : a;
    }

    // ---- invertible polynomial maps ----------------------------------------------------

    /** a0 + a1*x + a2*x^2 modulo 2^64 (and so modulo 2^32). Bijective: a1 odd, a2 even. */
    record Perm(long a0, long a1, long a2) {
        static Perm random(Random rng, boolean quadratic) {
            return new Perm(rng.nextLong(), rng.nextLong() | 1, quadratic ? rng.nextLong() << 1 : 0);
        }

        long eval(long x) { return a0 + a1 * x + a2 * x * x; }

        /** Bit j of eval(x) depends only on bits 0..j of x and flips with bit j of x. */
        long inverse(long y) {
            long x = 0;
            for (int j = 0; j < 64; j++) if (((eval(x) ^ y) >>> j & 1) != 0) x ^= 1L << j;
            return x;
        }

        Expr apply(Expr x) {
            if (a0 == 0 && a1 == 1 && a2 == 0) return x;
            if (a2 == 0) return new Bin('+', new Bin('*', new Const(a1), x), new Const(a0));
            return new Bin('+', new Bin('*', new Bin('+', new Bin('*', new Const(a2), x), new Const(a1)), x),
                    new Const(a0));
        }
    }

    // ---- bytecode rewriting ------------------------------------------------------------

    private static final int MAX_DEPTH = 4;

    private static Kind kindOf(int op) {
        return switch (op) {
            case IADD, LADD -> Kind.ADD;
            case ISUB, LSUB -> Kind.SUB;
            case IXOR, LXOR -> Kind.XOR;
            case IAND, LAND -> Kind.AND;
            case IOR, LOR -> Kind.OR;
            default -> null;
        };
    }

    static boolean isRewritable(AbstractInsnNode insn) {
        return kindOf(insn.getOpcode()) != null;
    }

    private static boolean uses(Expr expression, int variable) {
        if (expression instanceof Var v) return v.index() == variable;
        if (expression instanceof Bin b) return uses(b.left(), variable) || uses(b.right(), variable);
        return false;
    }

    /**
     * Replaces each site by a call to a private static helper. A keyed helper takes the live int key as
     * its last argument; the two arithmetic operands remain in their original JVM stack order.
     */
    static void rewriteArithmetic(ClassNode owner, MethodNode method, Collection<AbstractInsnNode> sites,
            int keySlot, Random rng, Predicate<AbstractInsnNode> hot, IntegralConstants.Outliner outliner) {
        int extraStack = 0;
        for (AbstractInsnNode insn : sites) {
            int op = insn.getOpcode();
            Kind kind = kindOf(op);
            boolean wide = op == LADD || op == LSUB || op == LXOR || op == LAND || op == LOR;
            int vars = keySlot >= 0 ? 3 : 2;
            boolean cheap = hot.test(insn);
            Expr expression = null;
            for (int attempt = 0; attempt < 32 && (expression == null || expression.depth() > MAX_DEPTH
                    || keySlot >= 0 && !uses(expression, 2)); attempt++) {
                expression = linear(kind, vars, rng, cheap ? 1 : 2, cheap ? 2 : 4);
            }
            if (keySlot >= 0 && !uses(expression, 2)) {
                expression = new Bin('+', expression, new Bin('-', new Var(2), new Var(2)));
            }

            InsnList helperCode = new InsnList();
            int operandSlots = wide ? 2 : 1;
            Expr emitted = expression;
            emitted.emit(helperCode, wide, (out, index, w) -> {
                if (index < 2) {
                    out.add(new VarInsnNode(wide ? LLOAD : ILOAD, index * operandSlots));
                } else {
                    out.add(new VarInsnNode(ILOAD, 2 * operandSlots));
                    if (w) out.add(new InsnNode(I2L));
                }
            });
            helperCode.add(new InsnNode(wide ? LRETURN : IRETURN));
            String descriptor = wide ? (keySlot >= 0 ? "(JJI)J" : "(JJ)J")
                    : (keySlot >= 0 ? "(III)I" : "(II)I");
            MethodInsnNode call = outliner.add("mba", descriptor, helperCode,
                    operandSlots * (emitted.depth() + 1), 2 * operandSlots + (keySlot >= 0 ? 1 : 0));

            InsnList callerCode = new InsnList();
            if (keySlot >= 0) {
                callerCode.add(new VarInsnNode(ILOAD, keySlot));
                extraStack = 1;
            }
            callerCode.add(call);
            method.instructions.insertBefore(insn, callerCode);
            method.instructions.remove(insn);
        }
        method.maxStack = Math.min(65535, method.maxStack + extraStack);
    }

    /** Rewrites int and long add, sub, xor, and, or in every original method with code. */
    public static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed) {
        var output = new LinkedHashMap<String, byte[]>();
        for (var entry : new TreeMap<>(classes).entrySet()) {
            var owner = new ClassNode();
            new ClassReader(entry.getValue()).accept(owner, ClassReader.EXPAND_FRAMES);
            if (!owner.name.equals(entry.getKey())) {
                throw new IllegalArgumentException("Expected " + entry.getKey() + " but class declares " + owner.name);
            }
            boolean changed = false;
            var originals = new ArrayList<MethodNode>(owner.methods);
            var outliner = new IntegralConstants.Outliner(owner);
            for (var method : originals) {
                if ((method.access & (ACC_NATIVE | ACC_ABSTRACT)) != 0) continue;
                var sites = new ArrayList<AbstractInsnNode>();
                for (var insn : method.instructions) if (isRewritable(insn)) sites.add(insn);
                if (sites.isEmpty()) continue;
                var rng = new Random(((long) seed << 32)
                        ^ (owner.name + '.' + method.name + method.desc).hashCode() ^ 0x4D4241L);
                rewriteArithmetic(owner, method, sites, -1, rng, insn -> false, outliner);
                changed = true;
            }
            if (!changed) {
                output.put(entry.getKey(), entry.getValue());
                continue;
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            owner.accept(writer);
            output.put(entry.getKey(), writer.toByteArray());
        }
        return output;
    }
}
