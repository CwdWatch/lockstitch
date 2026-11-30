package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.SortedMap;
import java.util.TreeMap;
import lockstitch.ir.Bits;
import lockstitch.ir.Graph;
import lockstitch.ir.Lift;
import lockstitch.ir.Lower;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;

/**
 * Replaces integral constants with bit-level reassembly from a pool of int locals.
 *
 * Within a stretch of straight-line code (no stack map frame inside), a pool of random
 * words is initialised just before its first constant. Every bit of every constant is the
 * XOR of three or four pool cells chosen through seeded per-word lane rotations, and the
 * pool is solved (GF(2) elimination) so those XORs give the constant. Unconstrained cells
 * stay random decoys. Pool locals lie beyond the original frames, so existing frames stay
 * valid: after a frame they are simply unset.
 */
public final class ConstantScramble {
    private ConstantScramble() {}

    private static final int UNITS_PER_POOL = 8;
    private static final int MAX_ADDED_INSNS = 12000;
    private static final int UNIT_RETRIES = 20;

    public static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed) {
        var out = new LinkedHashMap<String, byte[]>();
        classes.forEach((name, bytes) -> {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
            boolean changed = false;
            if ((node.version & 0xFFFF) >= V1_7) {
                for (var m : node.methods) {
                    if (m.instructions.size() == 0) continue;
                    var rnd = new Random(seed * 1_000_003L + (node.name + "." + m.name + m.desc).hashCode());
                    changed |= scramble(m, rnd);
                }
            }
            if (!changed) {
                out.put(name, bytes);
                return;
            }
            var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(cw);
            out.put(name, cw.toByteArray());
        });
        return out;
    }

    /** One 32-bit half of a constant: for each bit, the pool cells (word * 32 + lane) whose XOR it is. */
    private record Unit(int[][] cells, boolean[] bits) {}

    private record Site(AbstractInsnNode insn, long value, boolean wide, List<Unit> units) {}

    private static boolean scramble(MethodNode m, Random rnd) {
        List<List<Site>> pools = new ArrayList<>();
        List<Site> current = new ArrayList<>();
        int units = 0;
        for (AbstractInsnNode insn : m.instructions) {
            if (insn instanceof FrameNode) {
                if (!current.isEmpty()) pools.add(current);
                current = new ArrayList<>();
                units = 0;
                continue;
            }
            Site site = site(insn);
            if (site == null) continue;
            int u = site.wide ? 2 : 1;
            if (units + u > UNITS_PER_POOL) {
                pools.add(current);
                current = new ArrayList<>();
                units = 0;
            }
            current.add(site);
            units += u;
        }
        if (!current.isEmpty()) pools.add(current);
        if (pools.isEmpty()) return false;

        int base = m.maxLocals, maxPool = 0, maxTemps = 0, maxStack = m.maxStack, added = 0;
        for (var sites : pools) {
            int total = sites.stream().mapToInt(s -> s.wide ? 2 : 1).sum();
            maxPool = Math.max(maxPool, Math.max(4, (int) Math.ceil(total / 0.35)));
        }
        int tempBase = base + maxPool;
        boolean changed = false;
        for (var sites : pools) {
            int total = sites.stream().mapToInt(s -> s.wide ? 2 : 1).sum();
            int k = Math.max(4, (int) Math.ceil(total / 0.35));
            var system = new Elimination(k * 32);
            var done = new ArrayList<Site>();
            for (var site : sites) {
                if (added > MAX_ADDED_INSNS) break;
                if (plan(site, system, k, rnd)) done.add(site);
            }
            if (done.isEmpty()) continue;
            int[] cells = system.solve(rnd);
            var init = new InsnList();
            for (int w = 0; w < k; w++) {
                int word = 0;
                for (int i = 0; i < 32; i++) if (cells[w * 32 + i] != 0) word |= 1 << i;
                init.add(new LdcInsnNode(word));
                init.add(new VarInsnNode(ISTORE, base + w));
            }
            var words = new ArrayList<Lift.Word>();
            for (int w = 0; w < k; w++) words.add(new Lift.Word(base + w, 0));
            m.instructions.insertBefore(done.get(0).insn, init);
            added += init.size();
            for (var site : done) {
                var g = new Graph(rnd);
                int[] bits = new int[site.wide ? 64 : 32];
                for (int u = 0; u < site.units.size(); u++) {
                    int[][] cs = site.units.get(u).cells;
                    for (int j = 0; j < 32; j++) {
                        int x = Graph.FALSE;
                        for (int cell : cs[j]) x = g.xor(x, g.input(cell));
                        bits[u * 32 + j] = x;
                    }
                }
                var code = Lower.emit(new Lift.Result(g, words, List.of(bits), new TreeMap<>()), tempBase);
                maxTemps = Math.max(maxTemps, code.tempsUsed());
                maxStack = Math.max(maxStack, m.maxStack + code.maxStack());
                added += code.insns().size();
                m.instructions.insertBefore(site.insn, code.insns());
                m.instructions.remove(site.insn);
            }
            changed = true;
        }
        if (changed) {
            m.maxLocals = tempBase + maxTemps;
            m.maxStack = maxStack;
        }
        return changed;
    }

    private static Site site(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op >= ICONST_M1 && op <= ICONST_5) return new Site(insn, op - ICONST_0, false, new ArrayList<>());
        if (op == LCONST_0 || op == LCONST_1) return new Site(insn, op - LCONST_0, true, new ArrayList<>());
        if (op == BIPUSH || op == SIPUSH) return new Site(insn, ((IntInsnNode) insn).operand, false, new ArrayList<>());
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i) return new Site(insn, i, false, new ArrayList<>());
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long l) return new Site(insn, l, true, new ArrayList<>());
        return null;
    }

    /** Chooses cells for every bit of the site and adds the equations; false if none fit. */
    private static boolean plan(Site site, Elimination system, int k, Random rnd) {
        var trial = system.copy();
        for (int u = 0; u < (site.wide ? 2 : 1); u++) {
            long half = site.value >>> (32 * u);
            boolean ok = false;
            for (int attempt = 0; attempt < UNIT_RETRIES && !ok; attempt++) {
                var staged = trial.copy();
                int[][] cells = cells(k, rnd);
                boolean[] bits = new boolean[32];
                ok = true;
                for (int j = 0; j < 32 && ok; j++) {
                    bits[j] = (half >>> j & 1) != 0;
                    ok = staged.add(cells[j], bits[j]);
                }
                if (ok) {
                    trial = staged;
                    site.units.add(new Unit(cells, bits));
                }
            }
            if (!ok) {
                site.units.clear();
                return false;
            }
        }
        system.replaceWith(trial);
        return true;
    }

    /** Bit j of each chosen word sits in lane (j + rotation of j's group), groups chosen at random. */
    private static int[][] cells(int k, Random rnd) {
        int shares = 3 + rnd.nextInt(2);
        List<Integer> all = new ArrayList<>();
        for (int w = 0; w < k; w++) all.add(w);
        java.util.Collections.shuffle(all, rnd);
        int[][] cells = new int[32][shares];
        for (int s = 0; s < shares; s++) {
            int word = all.get(s);
            int groups = rnd.nextBoolean() ? 1 : 2;
            int[] rot = new int[groups];
            for (int i = 0; i < groups; i++) rot[i] = rnd.nextInt(32);
            for (int j = 0; j < 32; j++) {
                cells[j][s] = word * 32 + ((j + rot[rnd.nextInt(groups)]) & 31);
            }
        }
        return cells;
    }

    /** Incremental GF(2) elimination; each stored row has its lowest set column as pivot. */
    private static final class Elimination {
        final int n;
        Map<Integer, long[]> rows = new HashMap<>();

        Elimination(int n) { this.n = n; }

        Elimination copy() {
            var e = new Elimination(n);
            e.rows = new HashMap<>(rows);
            return e;
        }

        void replaceWith(Elimination other) { rows = other.rows; }

        /** Adds XOR(cells) = rhs; false if that contradicts earlier rows. */
        boolean add(int[] cells, boolean rhs) {
            long[] row = new long[(n >> 6) + 1];
            for (int c : cells) row[c >> 6] ^= 1L << c;
            if (rhs) row[n >> 6] ^= 1L << n;
            while (true) {
                int pivot = -1;
                for (int w = 0; w <= (n - 1) >> 6; w++) {
                    if (row[w] != 0) {
                        int c = w * 64 + Long.numberOfTrailingZeros(row[w]);
                        if (c < n) pivot = c;
                        break;
                    }
                }
                if (pivot < 0) return (row[n >> 6] >>> n & 1) == 0;
                long[] existing = rows.get(pivot);
                if (existing == null) {
                    rows.put(pivot, row);
                    return true;
                }
                for (int w = 0; w < row.length; w++) row[w] ^= existing[w];
            }
        }

        /** Free cells get random values; pivots are back-substituted from the highest column down. */
        int[] solve(Random rnd) {
            int[] x = new int[n];
            for (int c = 0; c < n; c++) x[c] = rnd.nextInt(2);
            var pivots = new ArrayList<>(rows.keySet());
            pivots.sort(java.util.Comparator.reverseOrder());
            for (int p : pivots) {
                long[] row = rows.get(p);
                int v = (int) (row[n >> 6] >>> n & 1);
                for (int c = p + 1; c < n; c++) if ((row[c >> 6] >>> c & 1) != 0) v ^= x[c];
                x[p] = v;
            }
            return x;
        }
    }
}
