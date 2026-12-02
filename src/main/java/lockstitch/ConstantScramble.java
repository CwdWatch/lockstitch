package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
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
    private static final int COUNTS = 6;
    private static final int MAX_CACHED = 4;
    private static final double POOL_DENSITY = 0.4;
    private static final int MAX_HELPER_CODE_BYTES = 60 * 1024;
    private static final int MAX_HELPER_PARAMETER_SLOTS = 240;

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
                // Helpers are output of this pass, not new input to it.
                var inputMethods = List.copyOf(node.methods);
                var takenNames = new java.util.HashSet<String>();
                inputMethods.forEach(m -> takenNames.add(m.name));
                int[] nextHelper = {0};
                for (var m : inputMethods) {
                    if (m.instructions.size() == 0 || !selection.allows(node.name, m, Pass.SCRAMBLE)) continue;
                    var rnd = new Random(seed * 1_000_003L + (node.name + "." + m.name + m.desc).hashCode());
                    changed |= scramble(node, m, rnd, takenNames, nextHelper);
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
    private record Unit(int[][] cells) {}

    /** role: 0 plain, 1 first of a repeated value (kept in a cache local), 2 later use (loads the cache). */
    private static final class Site {
        final AbstractInsnNode insn;
        final long value;
        final boolean wide;
        final List<Unit> units = new ArrayList<>();
        int stretch, role, cache;
        Site first;

        Site(AbstractInsnNode insn, long value, boolean wide) {
            this.insn = insn;
            this.value = value;
            this.wide = wide;
        }

        int units() { return role == 2 ? 0 : wide ? 2 : 1; }
    }

    private static boolean scramble(ClassNode owner, MethodNode m, Random rnd,
            java.util.Set<String> takenNames, int[] nextHelper) {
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
                    site.first = first;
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

        int base = m.maxLocals, maxPool = 4, maxStack = m.maxStack;
        for (var sites : pools) maxPool = Math.max(maxPool, poolSize(sites));
        int countBase = base + maxPool, cacheBase = countBase + COUNTS;
        boolean changed = false;
        int[] countValues = new int[COUNTS];
        int countStretch = -1, countInitializedStretch = -1;
        var worked = new java.util.HashSet<Site>();
        for (var sites : pools) {
            int k = poolSize(sites);
            int unitCount = sites.stream().mapToInt(Site::units).sum();
            var system = new Elimination(k * 32);
            var candidates = new ArrayList<Site>();
            int unit = 0;
            for (var site : sites) {
                if (site.role == 2) continue;
                plan(site, system, k, unit, unitCount, rnd);
                unit += site.units();
                candidates.add(site);
            }

            int candidateStretch = candidates.isEmpty() ? countStretch : candidates.get(0).stretch;
            int[] candidateCounts = countValues;
            if (!candidates.isEmpty() && candidateStretch != countStretch) {
                candidateCounts = new int[COUNTS];
                for (int i = 0; i < COUNTS; i++) candidateCounts[i] = rnd.nextInt();
            }
            var helpers = new LinkedHashMap<Site, Helper>();
            for (var site : candidates) {
                Helper helper = helper(site, candidateCounts, rnd, takenNames, nextHelper);
                if (helper != null) helpers.put(site, helper);
            }
            if (!helpers.isEmpty() && candidateStretch != countStretch) {
                countValues = candidateCounts;
                countStretch = candidateStretch;
            }
            for (var helper : helpers.values()) owner.methods.add(helper.method());
            worked.addAll(helpers.keySet());

            var done = new ArrayList<Site>();
            for (var site : sites) {
                if (site.role == 2 ? worked.contains(site.first) : helpers.containsKey(site)) done.add(site);
            }
            if (done.isEmpty()) continue;

            var init = new InsnList();
            if (!helpers.isEmpty()) {
                int[] cells = system.solve(rnd);
                for (int w = 0; w < k; w++) {
                    int word = 0;
                    for (int i = 0; i < 32; i++) if (cells[w * 32 + i] != 0) word |= 1 << i;
                    init.add(new LdcInsnNode(word));
                    init.add(new VarInsnNode(ISTORE, base + w));
                }
                // Count cells are shared by every pool in a frame-delimited stretch.
                if (candidateStretch != countInitializedStretch) {
                    for (int i = 0; i < COUNTS; i++) {
                        init.add(new LdcInsnNode(countValues[i]));
                        init.add(new VarInsnNode(ISTORE, countBase + i));
                    }
                    countInitializedStretch = candidateStretch;
                }
                Site first = helpers.keySet().iterator().next();
                m.instructions.insertBefore(first.insn, init);
            }

            for (var site : done) {
                var code = new InsnList();
                if (site.role == 2) {
                    code.add(new VarInsnNode(site.wide ? LLOAD : ILOAD, cacheBase + site.cache));
                } else {
                    Helper helper = helpers.get(site);
                    for (int w : helper.poolWords()) code.add(new VarInsnNode(ILOAD, base + w));
                    for (int i : helper.counts()) code.add(new VarInsnNode(ILOAD, countBase + i));
                    code.add(new MethodInsnNode(INVOKESTATIC, owner.name, helper.method().name,
                            helper.method().desc, (owner.access & ACC_INTERFACE) != 0));
                    maxStack = Math.max(maxStack, m.maxStack + helper.parameters());
                    if (site.role == 1) {
                        code.add(new InsnNode(site.wide ? DUP2 : DUP));
                        code.add(new VarInsnNode(site.wide ? LSTORE : ISTORE, cacheBase + site.cache));
                    }
                }
                m.instructions.insertBefore(site.insn, code);
                m.instructions.remove(site.insn);
            }
            changed = true;
        }
        if (changed) {
            m.maxLocals = cacheBase + 2 * MAX_CACHED;
            m.maxStack = maxStack;
        }
        return changed;
    }

    private record Helper(MethodNode method, int[] poolWords, int[] counts, int parameters) {}

    /** Builds one straight-line reassembly helper, compacting its pool and count parameters. */
    private static Helper helper(Site site, int[] countValues, Random rnd,
            java.util.Set<String> takenNames, int[] nextHelper) {
        var poolSet = new java.util.TreeSet<Integer>();
        for (var unit : site.units) for (var bit : unit.cells) for (int cell : bit) poolSet.add(cell / 32);
        int[] poolWords = poolSet.stream().mapToInt(Integer::intValue).toArray();
        var poolIndex = new HashMap<Integer, Integer>();
        for (int i = 0; i < poolWords.length; i++) poolIndex.put(poolWords[i], i);

        var graph = Graph.uniform(rnd.nextInt(4));
        int[] bits = new int[site.wide ? 64 : 32];
        for (int u = 0; u < site.units.size(); u++) {
            int[][] cells = site.units.get(u).cells;
            for (int j = 0; j < 32; j++) {
                int x = Graph.FALSE;
                for (int cell : cells[j]) {
                    int input = poolIndex.get(cell / 32) * 32 + cell % 32;
                    x = graph.xor(x, graph.input(input));
                }
                bits[u * 32 + j] = x;
            }
        }
        var words = new ArrayList<Lift.Word>();
        for (int i = 0; i < poolWords.length; i++) words.add(new Lift.Word(i, 0));
        var usedCounts = new java.util.TreeSet<Integer>();
        int oldTempBase = poolWords.length + COUNTS;
        Lower.Counts counts = (code, d) -> pushCount(code, d, countValues, poolWords.length, rnd, usedCounts);
        var lowered = Lower.emit(new Lift.Result(graph, words, List.of(bits), new TreeMap<>()), oldTempBase, counts);

        int[] countParams = usedCounts.stream().mapToInt(Integer::intValue).toArray();
        var countIndex = new HashMap<Integer, Integer>();
        for (int i = 0; i < countParams.length; i++) countIndex.put(countParams[i], i);
        for (AbstractInsnNode insn : lowered.insns()) {
            if (!(insn instanceof VarInsnNode var)) continue;
            if (var.var >= oldTempBase) var.var -= COUNTS - countParams.length;
            else if (var.var >= poolWords.length) {
                var.var = poolWords.length + countIndex.get(var.var - poolWords.length);
            }
        }

        int parameters = poolWords.length + countParams.length;
        if (parameters >= MAX_HELPER_PARAMETER_SLOTS) return null;
        lowered.insns().add(new InsnNode(site.wide ? LRETURN : IRETURN));
        if (bytecodeUpperBound(lowered.insns()) >= MAX_HELPER_CODE_BYTES) return null;

        String name;
        do name = "$scramble$" + nextHelper[0]++;
        while (!takenNames.add(name));
        String desc = "(" + "I".repeat(parameters) + ")" + (site.wide ? "J" : "I");
        var method = new MethodNode(ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC, name, desc, null, null);
        method.instructions.add(lowered.insns());
        method.maxLocals = parameters + lowered.tempsUsed();
        method.maxStack = lowered.maxStack();
        return new Helper(method, poolWords, countParams, parameters);
    }

    /** Every instruction emitted by Lower is at most this large; helpers contain no branches or switches. */
    private static int bytecodeUpperBound(InsnList code) {
        int bytes = 0;
        for (AbstractInsnNode insn : code) {
            if (insn instanceof VarInsnNode) bytes += 4;
            else if (insn instanceof LdcInsnNode || insn instanceof IntInsnNode) bytes += 3;
            else bytes += 1;
        }
        return bytes;
    }

    private static int poolSize(List<Site> sites) {
        int total = sites.stream().mapToInt(Site::units).sum();
        return Math.max(4, (int) Math.ceil(total / POOL_DENSITY));
    }

    /** Pushes an int whose low five bits are d: a count cell, a combination of two, or a cell plus a literal. */
    private static void pushCount(InsnList code, int d, int[] v, int base, Random rnd,
            java.util.Set<Integer> used) {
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
            used.add(i);
            code.add(new VarInsnNode(ILOAD, base + i));
            code.add(new LdcInsnNode(d - v[i] + (rnd.nextInt() << 5)));
            code.add(new InsnNode(IADD));
            return;
        }
        int[] f = found.get(rnd.nextInt(found.size()));
        used.add(f[0]);
        code.add(new VarInsnNode(ILOAD, base + f[0]));
        if (f[1] < 0) return;
        used.add(f[1]);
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

    /** Chooses independent scattered equations for every bit of the site. */
    private static void plan(Site site, Elimination system, int k, int firstUnit, int unitCount, Random rnd) {
        for (int u = 0; u < (site.wide ? 2 : 1); u++) {
            long half = site.value >>> (32 * u);
            int[][] cells = cells(k, firstUnit + u, unitCount, rnd);
            boolean[] bits = new boolean[32];
            for (int j = 0; j < 32; j++) {
                bits[j] = (half >>> j & 1) != 0;
                if (!system.add(cells[j], bits[j])) {
                    throw new IllegalStateException("Independent scramble equation became inconsistent");
                }
            }
            site.units.add(new Unit(cells));
        }
    }

    /** One share uses a word unique to this unit; the other two use distinct decoy words. */
    private static int[][] cells(int k, int uniqueWord, int unitCount, Random rnd) {
        var decoys = new ArrayList<Integer>();
        for (int w = unitCount; w < k; w++) decoys.add(w);
        java.util.Collections.shuffle(decoys, rnd);
        int[] words = {uniqueWord, decoys.get(0), decoys.get(1)};
        int[][] cells = new int[32][words.length];
        for (int s = 0; s < words.length; s++) {
            int rot = rnd.nextInt(32);
            for (int j = 0; j < 32; j++) cells[j][s] = words[s] * 32 + ((j + rot) & 31);
        }
        return cells;
    }

    /** Incremental GF(2) elimination; each stored row has its lowest set column as pivot. */
    private static final class Elimination {
        final int n;
        Map<Integer, long[]> rows = new HashMap<>();

        Elimination(int n) { this.n = n; }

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
