package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;

/**
 * Replaces integral constants with arithmetic on a small pool of locals.
 *
 * Within a stretch of straight-line code (no stack map frame inside), a pool of four int
 * cells and four long cells is built just before the first constant. Cell 0 is a literal;
 * every other cell is a random formula over earlier cells combined with a literal, so the
 * pool values are only known by running the chain. Each constant is then
 * {@code T(cells) op literal}, where T is a seeded form (xor, add, sub, mul, rotation whose
 * count is another cell) and the literal is solved so the result is the constant. The code
 * contains no shift or mask constants, only random-looking literals. A value used twice in
 * a stretch is computed once and kept in a local.
 *
 * Pool and cache locals lie beyond the original frames, so existing frames stay valid:
 * after a frame they are unset and every stretch rebuilds what it reads.
 */
public final class ConstantScramble {
    private ConstantScramble() {}

    private static final int CELLS = 4;
    private static final int MAX_CACHED = 4;
    private static final int MAX_ADDED_INSNS = 3000;
    private static final int INT_BASE = 0, LONG_BASE = CELLS, CACHE_BASE = CELLS * 3;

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

    private record Site(AbstractInsnNode insn, long value, boolean wide) {}

    /** T over cells a, b, r (kind), then combined with the literal by fin. */
    private record Form(int kind, int a, int b, int r, int fin) {}

    private static final int KINDS = 8, FINS = 4;

    private static boolean scramble(MethodNode m, Random rnd) {
        List<List<Site>> stretches = new ArrayList<>();
        List<Site> current = new ArrayList<>();
        for (AbstractInsnNode insn : m.instructions) {
            if (insn instanceof FrameNode) {
                if (!current.isEmpty()) stretches.add(current);
                current = new ArrayList<>();
                continue;
            }
            Site site = site(insn);
            if (site != null) current.add(site);
        }
        if (!current.isEmpty()) stretches.add(current);

        int base = m.maxLocals, maxSlots = 0, maxStack = m.maxStack, added = 0;
        boolean changed = false;
        for (var sites : stretches) {
            var cache = new HashMap<String, Integer>();
            var counts = new HashMap<String, Integer>();
            for (var s : sites) counts.merge(key(s), 1, Integer::sum);
            int nextCache = CACHE_BASE;
            boolean ints = false, longs = false, init = false;
            int[] iv = new int[CELLS];
            long[] lv = new long[CELLS];
            for (var site : sites) {
                if (added > MAX_ADDED_INSNS) break;
                var code = new InsnList();
                Integer slot = cache.get(key(site));
                if (slot != null) {
                    code.add(new VarInsnNode(site.wide ? LLOAD : ILOAD, base + slot));
                } else {
                    if (!init) {
                        for (var s : sites) { ints |= !s.wide; longs |= s.wide; }
                        var pre = new InsnList();
                        if (ints) initInts(pre, base + INT_BASE, iv, rnd);
                        if (longs) initLongs(pre, base + LONG_BASE, lv, rnd);
                        m.instructions.insertBefore(site.insn, pre);
                        added += pre.size();
                        init = true;
                    }
                    if (site.wide) emitSite(code, form(rnd, CELLS, iv, lv, true), site.value, lv, base + LONG_BASE, true);
                    else emitSite(code, form(rnd, CELLS, iv, lv, false), site.value, iv, base + INT_BASE, false);
                    if (counts.get(key(site)) > 1 && cache.size() < MAX_CACHED) {
                        int s = nextCache;
                        nextCache += site.wide ? 2 : 1;
                        cache.put(key(site), s);
                        code.add(new InsnNode(site.wide ? DUP2 : DUP));
                        code.add(new VarInsnNode(site.wide ? LSTORE : ISTORE, base + s));
                    }
                }
                maxSlots = Math.max(maxSlots, Math.max(CACHE_BASE, nextCache));
                maxStack = Math.max(maxStack, m.maxStack + 6);
                added += code.size();
                m.instructions.insertBefore(site.insn, code);
                m.instructions.remove(site.insn);
                changed = true;
            }
        }
        if (changed) {
            m.maxLocals = base + maxSlots;
            m.maxStack = maxStack;
        }
        return changed;
    }

    private static String key(Site s) { return (s.wide ? "L" : "I") + s.value; }

    private static Site site(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op >= ICONST_M1 && op <= ICONST_5) return new Site(insn, op - ICONST_0, false);
        if (op == LCONST_0 || op == LCONST_1) return new Site(insn, op - LCONST_0, true);
        if (op == BIPUSH || op == SIPUSH) return new Site(insn, ((IntInsnNode) insn).operand, false);
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i) return new Site(insn, i, false);
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long l) return new Site(insn, l, true);
        return null;
    }

    private static void initInts(InsnList out, int slot, int[] v, Random rnd) {
        v[0] = rnd.nextInt();
        pushInt(out, v[0]);
        out.add(new VarInsnNode(ISTORE, slot));
        for (int i = 1; i < CELLS; i++) {
            var f = form(rnd, i, v, null, false);
            int lit = rnd.nextInt();
            emitInt(out, f, lit, slot);
            v[i] = evalInt(f, lit, v);
            out.add(new VarInsnNode(ISTORE, slot + i));
        }
    }

    private static void initLongs(InsnList out, int slot, long[] v, Random rnd) {
        v[0] = rnd.nextLong();
        pushLong(out, v[0]);
        out.add(new VarInsnNode(LSTORE, slot));
        for (int i = 1; i < CELLS; i++) {
            var f = form(rnd, i, null, v, true);
            long lit = rnd.nextLong();
            emitLong(out, f, lit, slot);
            v[i] = evalLong(f, lit, v);
            out.add(new VarInsnNode(LSTORE, slot + 2 * i));
        }
    }

    /** Emits code that pushes {@code value}, using the cells already initialised in {@code vals}. */
    private static void emitSite(InsnList out, Form f, long value, Object vals, int slot, boolean wide) {
        if (wide) {
            long[] v = (long[]) vals;
            emitLong(out, f, solveLong(f, value, v), slot);
        } else {
            int[] v = (int[]) vals;
            emitInt(out, f, solveInt(f, (int) value, v), slot);
        }
    }

    /** A random form over the first n cells whose T value has mixed bits, so the literal never equals the constant. */
    private static Form form(Random rnd, int n, int[] iv, long[] lv, boolean wide) {
        while (true) {
            var f = new Form(rnd.nextInt(KINDS), rnd.nextInt(n), rnd.nextInt(n), rnd.nextInt(n), rnd.nextInt(FINS));
            int bits = wide ? Long.bitCount(tLong(f, lv)) : Integer.bitCount(tInt(f, iv));
            int span = wide ? 64 : 32;
            if (bits >= span / 4 && bits <= span - span / 4) return f;
        }
    }

    // ---- int forms ----

    private static int tInt(Form f, int[] v) {
        int a = v[f.a], b = v[f.b];
        return switch (f.kind) {
            case 0 -> a;
            case 1 -> a ^ b;
            case 2 -> a + b;
            case 3 -> a - b;
            case 4 -> Integer.rotateLeft(a, v[f.r]);
            case 5 -> Integer.rotateLeft(a, v[f.r]) ^ b;
            case 6 -> a * b;
            default -> Integer.rotateLeft(a, v[f.r]) + b;
        };
    }

    private static int evalInt(Form f, int lit, int[] v) {
        int t = tInt(f, v);
        return switch (f.fin) {
            case 0 -> t ^ lit;
            case 1 -> t + lit;
            case 2 -> t - lit;
            default -> lit - t;
        };
    }

    private static int solveInt(Form f, int c, int[] v) {
        int t = tInt(f, v);
        return switch (f.fin) {
            case 0 -> c ^ t;
            case 1 -> c - t;
            case 2 -> t - c;
            default -> c + t;
        };
    }

    private static void emitInt(InsnList out, Form f, int lit, int slot) {
        if (f.fin == 3) pushInt(out, lit);
        emitT(out, f, slot, false);
        if (f.fin != 3) pushInt(out, lit);
        out.add(new InsnNode(switch (f.fin) {
            case 0 -> IXOR;
            case 1 -> IADD;
            default -> ISUB;
        }));
    }

    // ---- long forms (cells are long, rotation counts are the matching int-sized low bits of long cells) ----

    private static long tLong(Form f, long[] v) {
        long a = v[f.a], b = v[f.b];
        int r = (int) v[f.r];
        return switch (f.kind) {
            case 0 -> a;
            case 1 -> a ^ b;
            case 2 -> a + b;
            case 3 -> a - b;
            case 4 -> Long.rotateLeft(a, r);
            case 5 -> Long.rotateLeft(a, r) ^ b;
            case 6 -> a * b;
            default -> Long.rotateLeft(a, r) + b;
        };
    }

    private static long evalLong(Form f, long lit, long[] v) {
        long t = tLong(f, v);
        return switch (f.fin) {
            case 0 -> t ^ lit;
            case 1 -> t + lit;
            case 2 -> t - lit;
            default -> lit - t;
        };
    }

    private static long solveLong(Form f, long c, long[] v) {
        long t = tLong(f, v);
        return switch (f.fin) {
            case 0 -> c ^ t;
            case 1 -> c - t;
            case 2 -> t - c;
            default -> c + t;
        };
    }

    private static void emitLong(InsnList out, Form f, long lit, int slot) {
        if (f.fin == 3) pushLong(out, lit);
        emitT(out, f, slot, true);
        if (f.fin != 3) pushLong(out, lit);
        out.add(new InsnNode(switch (f.fin) {
            case 0 -> LXOR;
            case 1 -> LADD;
            default -> LSUB;
        }));
    }

    // ---- shared ----

    private static void load(InsnList out, int slot, int cell, boolean wide) {
        out.add(wide ? new VarInsnNode(LLOAD, slot + 2 * cell) : new VarInsnNode(ILOAD, slot + cell));
    }

    /** The count of a long rotation is the low half of a long cell, so it is read with L2I. */
    private static void count(InsnList out, int slot, int cell, boolean wide, boolean negate) {
        load(out, slot, cell, wide);
        if (wide) out.add(new InsnNode(L2I));
        if (negate) out.add(new InsnNode(INEG));
    }

    private static void rotate(InsnList out, int slot, int a, int r, boolean wide) {
        load(out, slot, a, wide);
        count(out, slot, r, wide, false);
        out.add(new InsnNode(wide ? LSHL : ISHL));
        load(out, slot, a, wide);
        count(out, slot, r, wide, true);
        out.add(new InsnNode(wide ? LUSHR : IUSHR));
        out.add(new InsnNode(wide ? LOR : IOR));
    }

    private static void emitT(InsnList out, Form f, int slot, boolean wide) {
        switch (f.kind) {
            case 0 -> load(out, slot, f.a, wide);
            case 1, 2, 3, 6 -> {
                load(out, slot, f.a, wide);
                load(out, slot, f.b, wide);
                out.add(new InsnNode(switch (f.kind) {
                    case 1 -> wide ? LXOR : IXOR;
                    case 2 -> wide ? LADD : IADD;
                    case 3 -> wide ? LSUB : ISUB;
                    default -> wide ? LMUL : IMUL;
                }));
            }
            case 4 -> rotate(out, slot, f.a, f.r, wide);
            default -> {
                rotate(out, slot, f.a, f.r, wide);
                load(out, slot, f.b, wide);
                out.add(new InsnNode(f.kind == 5 ? (wide ? LXOR : IXOR) : (wide ? LADD : IADD)));
            }
        }
    }

    private static void pushInt(InsnList out, int v) {
        if (v >= -1 && v <= 5) out.add(new InsnNode(ICONST_0 + v));
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) out.add(new IntInsnNode(BIPUSH, v));
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) out.add(new IntInsnNode(SIPUSH, v));
        else out.add(new LdcInsnNode(v));
    }

    private static void pushLong(InsnList out, long v) {
        if (v == 0 || v == 1) out.add(new InsnNode(LCONST_0 + (int) v));
        else out.add(new LdcInsnNode(v));
    }
}
