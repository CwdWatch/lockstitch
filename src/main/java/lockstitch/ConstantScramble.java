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
 * Within a stretch of straight-line code (no stack map frame inside), a pool of words is
 * initialised just before its first constant. Every bit of every constant is the XOR of
 * three bits taken from three different pool words, each word rotated as a whole; the pool
 * is solved (GF(2) elimination) so those XORs give the constant. Unconstrained cells stay
 * random decoys. Rotation counts are never literals: they come from a few count locals
 * (ints, also plain literals), combined by xor/add/sub. Pool and count cells are plain
 * int literals, so a later KeyThreading pass key-encodes them. Pool locals lie beyond the
 * original frames, so existing frames stay valid. A value used twice in a stretch is
 * reassembled once.
 */
public final class ConstantScramble {
    private ConstantScramble() {}

    private static final int UNITS_PER_POOL = 12;
    private static final int MAX_ADDED_INSNS = 4000;
    private static final int COUNTS = 6;
    private static final int MAX_CACHED = 4;
    private static final double POOL_DENSITY = 0.4;
    private static final int UNIT_RETRIES = 20;

    public static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed) {
        return transform(classes, seed, Selection.ALL);
    }

    static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed, Selection selection) {
        var out = new LinkedHashMap<String, byte[]>();
        classes.forEach((name, bytes) -> {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
            boolean changed = false;
            if ((node.version & 0xFFFF) >= V1_7) {
                for (var m : node.methods) {
                    if (m.instructions.size() == 0 || !selection.allows(node.name, m, Pass.SCRAMBLE)) continue;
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

    /** role: 0 plain, 1 first of a repeated value (kept in a cache local), 2 later use (loads the cache). */
    private static final class Site {
        final AbstractInsnNode insn;
        final long value;
        final boolean wide;
        final List<Unit> units = new ArrayList<>();
        int stretch, role, cache;
        boolean done;

        Site(AbstractInsnNode insn, long value, boolean wide) {
            this.insn = insn;
            this.value = value;
            this.wide = wide;
        }

        int units() { return role == 2 ? 0 : wide ? 2 : 1; }
    }

    private static boolean scramble(MethodNode m, Random rnd) {
        List<List<Site>> pools = new ArrayList<>();
        List<Site> current = new ArrayList<>();
        var firsts = new HashMap<String, Site>();
        int units = 0, stretch = 0, cached = 0;
        for (AbstractInsnNode insn : m.instructions) {
            if (insn instanceof FrameNode) {
                if (!current.isEmpty()) pools.add(current);
                current = new ArrayList<>();
                units = 0;
                stretch++;
                cached = 0;
                firsts.clear();
                continue;
            }
            Site site = site(insn);
            if (site == null) continue;
            site.stretch = stretch;
            String key = (site.wide ? "L" : "I") + site.value;
            Site first = firsts.get(key);
            if (first != null) {
                if (first.role == 0 && cached < MAX_CACHED) {
                    first.role = 1;
                    first.cache = cached++ * 2;
                }
                if (first.role == 1) {
                    site.role = 2;
                    site.cache = first.cache;
                }
            } else firsts.put(key, site);
            if (site.units() > 0 && units + site.units() > UNITS_PER_POOL) {
                pools.add(current);
                current = new ArrayList<>();
                units = 0;
            }
            current.add(site);
            units += site.units();
        }
        if (!current.isEmpty()) pools.add(current);
        if (pools.isEmpty()) return false;

        int base = m.maxLocals, maxPool = 4, maxTemps = 0, maxStack = m.maxStack, added = 0;
        for (var sites : pools) maxPool = Math.max(maxPool, poolSize(sites));
        int countBase = base + maxPool, cacheBase = countBase + COUNTS, tempBase = cacheBase + 2 * MAX_CACHED;
        boolean changed = false;
        int[] countValues = new int[COUNTS];
        int countStretch = -1;
        var worked = new java.util.HashSet<Site>();
        for (var sites : pools) {
            int k = poolSize(sites);
            var system = new Elimination(k * 32);
            var done = new ArrayList<Site>();
            for (var site : sites) {
                if (added > MAX_ADDED_INSNS) break;
                if (site.role == 2) {
                    if (worked.contains(firstOf(sites, pools, site))) done.add(site);
                    continue;
                }
                if (plan(site, system, k, rnd)) {
                    done.add(site);
                    worked.add(site);
                }
            }
            var planned = done.stream().filter(x -> x.role != 2).toList();
            if (planned.isEmpty() && done.isEmpty()) continue;
            var init = new InsnList();
            if (!planned.isEmpty()) {
                int[] cells = system.solve(rnd);
                for (int w = 0; w < k; w++) {
                    int word = 0;
                    for (int i = 0; i < 32; i++) if (cells[w * 32 + i] != 0) word |= 1 << i;
                    init.add(new LdcInsnNode(word));
                    init.add(new VarInsnNode(ISTORE, base + w));
                }
                if (planned.get(0).stretch != countStretch) {
                    countStretch = planned.get(0).stretch;
                    for (int i = 0; i < COUNTS; i++) {
                        countValues[i] = rnd.nextInt();
                        init.add(new LdcInsnNode(countValues[i]));
                        init.add(new VarInsnNode(ISTORE, countBase + i));
                    }
                }
                m.instructions.insertBefore(planned.get(0).insn, init);
                added += init.size();
            }
            var words = new ArrayList<Lift.Word>();
            for (int w = 0; w < k; w++) words.add(new Lift.Word(base + w, 0));
            Lower.Counts counts = (code, d) -> pushCount(code, d, countValues, countBase, rnd);
            for (var site : done) {
                var code = new InsnList();
                if (site.role == 2) {
                    code.add(new VarInsnNode(site.wide ? LLOAD : ILOAD, cacheBase + site.cache));
                    added += 1;
                } else {
                    var g = Graph.uniform(rnd.nextInt(4));
                    int[] bits = new int[site.wide ? 64 : 32];
                    for (int u = 0; u < site.units.size(); u++) {
                        int[][] cs = site.units.get(u).cells;
                        for (int j = 0; j < 32; j++) {
                            int x = Graph.FALSE;
                            for (int cell : cs[j]) x = g.xor(x, g.input(cell));
                            bits[u * 32 + j] = x;
                        }
                    }
                    var lowered = Lower.emit(new Lift.Result(g, words, List.of(bits), new TreeMap<>()), tempBase, counts);
                    maxTemps = Math.max(maxTemps, lowered.tempsUsed());
                    maxStack = Math.max(maxStack, m.maxStack + lowered.maxStack());
                    code = lowered.insns();
                    if (site.role == 1) {
                        code.add(new InsnNode(site.wide ? DUP2 : DUP));
                        code.add(new VarInsnNode(site.wide ? LSTORE : ISTORE, cacheBase + site.cache));
                    }
                    added += code.size();
                }
                m.instructions.insertBefore(site.insn, code);
                m.instructions.remove(site.insn);
            }
            changed |= !done.isEmpty();
        }
        if (changed) {
            m.maxLocals = tempBase + maxTemps;
            m.maxStack = maxStack;
        }
        return changed;
    }

    private static Site firstOf(List<Site> pool, List<List<Site>> pools, Site later) {
        Site best = null;
        for (var p : pools) {
            for (var s : p) {
                if (s == later) return best;
                if (s.role == 1 && s.cache == later.cache && s.stretch == later.stretch) best = s;
            }
        }
        return best;
    }

    private static int poolSize(List<Site> sites) {
        int total = sites.stream().mapToInt(Site::units).sum();
        return Math.max(4, (int) Math.ceil(total / POOL_DENSITY));
    }

    /** Pushes an int whose low five bits are d: a count cell, a combination of two, or a cell plus a literal. */
    private static void pushCount(InsnList code, int d, int[] v, int base, Random rnd) {
        var found = new ArrayList<int[]>();
        for (int i = 0; i < v.length; i++) {
            if ((v[i] & 31) == d) found.add(new int[]{i, -1, 0});
            for (int j = 0; j < v.length; j++) {
                if (((v[i] ^ v[j]) & 31) == d) found.add(new int[]{i, j, 0});
                if (((v[i] + v[j]) & 31) == d) found.add(new int[]{i, j, 1});
                if (((v[i] - v[j]) & 31) == d) found.add(new int[]{i, j, 2});
            }
        }
        if (found.isEmpty()) {
            int i = rnd.nextInt(v.length);
            code.add(new VarInsnNode(ILOAD, base + i));
            code.add(new LdcInsnNode(d - v[i] + (rnd.nextInt() << 5)));
            code.add(new InsnNode(IADD));
            return;
        }
        int[] f = found.get(rnd.nextInt(found.size()));
        code.add(new VarInsnNode(ILOAD, base + f[0]));
        if (f[1] < 0) return;
        code.add(new VarInsnNode(ILOAD, base + f[1]));
        code.add(new InsnNode(f[2] == 0 ? IXOR : f[2] == 1 ? IADD : ISUB));
    }

    private static Site site(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op >= ICONST_M1 && op <= ICONST_5) return new Site(insn, op - ICONST_0, false);
        if (op == LCONST_0 || op == LCONST_1) return new Site(insn, op - LCONST_0, true);
        if (op == BIPUSH || op == SIPUSH) return new Site(insn, ((IntInsnNode) insn).operand, false);
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i) return new Site(insn, i, false);
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long l) return new Site(insn, l, true);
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

    /** Bit j of each of three chosen words sits in lane (j + rotation of that word). */
    private static int[][] cells(int k, Random rnd) {
        int shares = 3;
        List<Integer> all = new ArrayList<>();
        for (int w = 0; w < k; w++) all.add(w);
        java.util.Collections.shuffle(all, rnd);
        int[][] cells = new int[32][shares];
        for (int s = 0; s < shares; s++) {
            int word = all.get(s), rot = rnd.nextInt(32);
            for (int j = 0; j < 32; j++) cells[j][s] = word * 32 + ((j + rot) & 31);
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
