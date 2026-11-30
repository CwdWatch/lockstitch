package lockstitch.ir;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Generates bytecode for a lifted graph. Bits are packed into int words (one bit per lane).
 * Gates sharing an operator and operand words are evaluated by one word operation, after
 * rotating the second operand so the lanes line up; other lanes of the result are junk
 * and are masked out when a value is assembled.
 */
public final class Lower {
    private Lower() {}

    /**
     * @param insns code that pushes the stack values and stores the locals of the lifted run
     * @param maxStack operand stack needed by {@code insns} on top of an empty stack
     * @param tempsUsed number of local slots used from {@code firstTemp} on
     */
    public record Code(InsnList insns, int maxStack, int tempsUsed) {}

    private record Key(Graph.Op op, int a, int b, int d) {}

    /** One word operation: dst = a OP rotl(b, d), or NOT a, or a long-local half loaded into dst. */
    private record Step(Graph.Op op, int dst, int a, int b, int d, int slot, int part) {}

    private record Piece(int word, int rot, int mask) {}

    /** Supplies rotation and shift counts: pushes an int whose low five bits are d (0 < d < 32). */
    public interface Counts {
        void push(InsnList code, int d);
    }

    public static Code emit(Lift.Result lifted, int firstTemp) {
        return new Emitter(lifted, firstTemp, null).emit();
    }

    /** Like {@link #emit(Lift.Result, int)}, but counts come from {@code counts} instead of literals. */
    public static Code emit(Lift.Result lifted, int firstTemp, Counts counts) {
        return new Emitter(lifted, firstTemp, counts).emit();
    }

    private static final class Emitter {
        final Graph g;
        final Lift.Result in;
        final int firstTemp;
        final int[] word, lane;
        int words;
        final List<Step> steps = new ArrayList<>();
        final List<int[]> roots = new ArrayList<>(); // stack roots first, then local roots
        final Map<Integer, Integer> lastUse = new HashMap<>();
        final List<Integer> physical = new ArrayList<>();
        final ArrayDeque<Integer> free = new ArrayDeque<>();
        int nextTemp, tempEnd;
        final InsnList code = new InsnList();
        int stackDepth, maxStack;

        final Counts counts;

        Emitter(Lift.Result in, int firstTemp, Counts counts) {
            this.counts = counts;
            this.in = in;
            this.g = in.graph();
            this.firstTemp = firstTemp;
            word = new int[g.size()];
            lane = new int[g.size()];
            words = in.words().size();
        }

        Code emit() {
            boolean[] live = new boolean[g.size()];
            List<int[]> stackRoots = in.stack();
            List<Integer> localSlots = new ArrayList<>(in.locals().keySet());
            for (int[] r : stackRoots) mark(live, r);
            for (int s : localSlots) mark(live, in.locals().get(s));
            for (int n = g.size() - 1; n > 1; n--) {
                if (!live[n]) continue;
                if (g.op(n) == Graph.Op.NOT) live[g.left(n)] = true;
                else if (g.op(n) != Graph.Op.INPUT) { live[g.left(n)] = true; live[g.right(n)] = true; }
            }
            schedule(live);

            int dirtySlots = 0;
            Map<Integer, Integer> dirtyTemp = new LinkedHashMap<>();
            for (int s : localSlots) {
                dirtyTemp.put(s, firstTemp + dirtySlots);
                dirtySlots += in.locals().get(s).length / 32;
            }
            nextTemp = tempEnd = firstTemp + dirtySlots;
            int words0 = in.words().size();
            for (int w = 0; w < words; w++) {
                physical.add(w < words0 && in.words().get(w).part() == 0 ? in.words().get(w).slot() : -1);
            }
            computeLastUse(stackRoots, localSlots);

            for (int i = 0; i < steps.size(); i++) emitStep(i, steps.get(i));
            for (int s : localSlots) {
                int[] bits = in.locals().get(s);
                assemble(bits);
                code.add(new VarInsnNode(bits.length == 64 ? LSTORE : ISTORE, dirtyTemp.get(s)));
                stackDepth -= bits.length / 32;
            }
            for (int[] bits : stackRoots) {
                assemble(bits);
            }
            for (int s : localSlots) {
                int[] bits = in.locals().get(s);
                code.add(new VarInsnNode(bits.length == 64 ? LLOAD : ILOAD, dirtyTemp.get(s)));
                code.add(new VarInsnNode(bits.length == 64 ? LSTORE : ISTORE, s));
            }
            return new Code(code, maxStack + 6, tempEnd - firstTemp);
        }

        void mark(boolean[] live, int[] bits) {
            for (int n : bits) live[n] = true;
        }

        void schedule(boolean[] live) {
            int[] level = new int[g.size()];
            Map<Integer, Integer> loaded = new HashMap<>();
            List<List<Integer>> byLevel = new ArrayList<>();
            for (int n = 2; n < g.size(); n++) {
                if (!live[n]) continue;
                switch (g.op(n)) {
                    case INPUT -> {
                        int w = g.inputId(n) / 32;
                        word[n] = w;
                        lane[n] = g.inputId(n) % 32;
                        if (in.words().get(w).part() != 0 && loaded.putIfAbsent(w, w) == null) {
                            Lift.Word lw = in.words().get(w);
                            steps.add(new Step(null, w, 0, 0, 0, lw.slot(), lw.part()));
                        }
                    }
                    case NOT -> level[n] = level[g.left(n)] + 1;
                    default -> level[n] = Math.max(level[g.left(n)], level[g.right(n)]) + 1;
                }
                if (level[n] > 0) {
                    while (byLevel.size() < level[n]) byLevel.add(new ArrayList<>());
                    byLevel.get(level[n] - 1).add(n);
                }
            }
            for (List<Integer> nodes : byLevel) {
                Map<Key, List<Integer>> groups = new LinkedHashMap<>();
                for (int n : nodes) {
                    Key k;
                    if (g.op(n) == Graph.Op.NOT) k = new Key(Graph.Op.NOT, word[g.left(n)], -1, 0);
                    else {
                        int x = g.left(n), y = g.right(n);
                        k = new Key(g.op(n), word[x], word[y], (lane[x] - lane[y]) & 31);
                    }
                    groups.computeIfAbsent(k, z -> new ArrayList<>()).add(n);
                }
                for (var e : groups.entrySet()) {
                    Key k = e.getKey();
                    int dst = words++;
                    steps.add(new Step(k.op(), dst, k.a(), k.b(), k.d(), 0, 0));
                    for (int n : e.getValue()) {
                        word[n] = dst;
                        lane[n] = lane[g.left(n)];
                    }
                }
            }
        }

        void computeLastUse(List<int[]> stackRoots, List<Integer> localSlots) {
            for (int i = 0; i < steps.size(); i++) {
                Step s = steps.get(i);
                if (s.op() == null) continue;
                lastUse.put(s.a(), i);
                if (s.op() != Graph.Op.NOT) lastUse.put(s.b(), i);
            }
            int pos = steps.size();
            List<int[]> all = new ArrayList<>();
            for (int s : localSlots) all.add(in.locals().get(s));
            all.addAll(stackRoots);
            for (int[] bits : all) {
                for (int half = 0; half < bits.length; half += 32) {
                    for (Piece p : pieces(bits, half, half + 32)) lastUse.put(p.word(), pos);
                }
                pos++;
            }
        }

        int slot(int w) { return physical.get(w); }

        void emitStep(int i, Step s) {
            if (s.op() == null) {
                code.add(new VarInsnNode(LLOAD, s.slot()));
                if (s.part() == 2) { push(32); code.add(new InsnNode(LUSHR)); }
                code.add(new InsnNode(L2I));
            } else {
                load(s.a());
                if (s.op() == Graph.Op.NOT) {
                    code.add(new InsnNode(ICONST_M1));
                    code.add(new InsnNode(IXOR));
                } else {
                    load(s.b());
                    rotate(s.d());
                    code.add(new InsnNode(switch (s.op()) {
                        case AND -> IAND;
                        case OR -> IOR;
                        default -> IXOR;
                    }));
                }
            }
            if (s.op() != null) {
                release(s.a(), i);
                if (s.op() != Graph.Op.NOT) release(s.b(), i);
            }
            int slot = free.isEmpty() ? nextTemp++ : free.pop();
            tempEnd = Math.max(tempEnd, nextTemp);
            physical.set(s.dst(), slot);
            code.add(new VarInsnNode(ISTORE, slot));
        }

        /** Input int locals keep their own slot; every other word lives in a recycled temp. */
        void release(int w, int step) {
            boolean temp = w >= in.words().size() || in.words().get(w).part() != 0;
            if (temp && lastUse.getOrDefault(w, -1) == step && !free.contains(slot(w))) free.push(slot(w));
        }

        void load(int w) { code.add(new VarInsnNode(ILOAD, slot(w))); }

        void push(int v) {
            if (v >= -1 && v <= 5) code.add(new InsnNode(ICONST_0 + v));
            else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) code.add(new IntInsnNode(BIPUSH, v));
            else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) code.add(new IntInsnNode(SIPUSH, v));
            else code.add(new LdcInsnNode(v));
        }

        /** Rotates the int on top of the stack, which was just loaded from some word, left by d. */
        void rotate(int d) {
            if (d == 0) return;
            code.add(new InsnNode(DUP));
            shiftCount(d, false);
            code.add(new InsnNode(ISHL));
            code.add(new InsnNode(SWAP));
            shiftCount(d, true);
            code.add(new InsnNode(IUSHR));
            code.add(new InsnNode(IOR));
        }

        /** Pushes d, or 32 - d when right is set. */
        void shiftCount(int d, boolean right) {
            if (counts == null) {
                push(right ? 32 - d : d);
                return;
            }
            counts.push(code, d);
            if (right) code.add(new InsnNode(INEG));
        }

        List<Piece> pieces(int[] bits, int from, int to) {
            Map<Long, Integer> masks = new LinkedHashMap<>();
            for (int j = from; j < to; j++) {
                int n = bits[j];
                if (n <= Graph.TRUE) continue;
                int rot = (j - from - lane[n]) & 31;
                masks.merge(((long) word[n] << 8) | rot, 1 << (j - from), (x, y) -> x | y);
            }
            List<Piece> r = new ArrayList<>();
            masks.forEach((k, m) -> r.add(new Piece((int) (k >> 8), (int) (k & 255), m)));
            return r;
        }

        void assemble(int[] bits) {
            if (bits.length == 64) {
                assembleInt(bits, 32, 64);
                code.add(new InsnNode(I2L));
                push(32);
                code.add(new InsnNode(LSHL));
                assembleInt(bits, 0, 32);
                code.add(new InsnNode(I2L));
                code.add(new LdcInsnNode(0xFFFFFFFFL));
                code.add(new InsnNode(LAND));
                code.add(new InsnNode(LOR));
                stackDepth += 2;
                maxStack = Math.max(maxStack, stackDepth + 4);
            } else {
                assembleInt(bits, 0, 32);
                stackDepth += 1;
                maxStack = Math.max(maxStack, stackDepth + 4);
            }
        }

        void assembleInt(int[] bits, int from, int to) {
            int constant = 0;
            for (int j = from; j < to; j++) if (bits[j] == Graph.TRUE) constant |= 1 << (j - from);
            boolean any = false;
            for (Piece p : pieces(bits, from, to)) {
                load(p.word());
                int m = p.mask(), d = p.rot();
                if (d != 0 && (m & ((1 << d) - 1)) == 0) {
                    shiftCount(d, false);
                    code.add(new InsnNode(ISHL));
                } else if (d != 0 && (m >>> d) == 0) {
                    shiftCount(d, true);
                    code.add(new InsnNode(IUSHR));
                } else rotate(d);
                // Bits that moved by a pure shift or were never junk need no mask when all lanes are kept.
                if (m != -1) { push(m); code.add(new InsnNode(IAND)); }
                if (any) code.add(new InsnNode(IOR));
                any = true;
            }
            if (constant != 0 || !any) {
                push(constant);
                if (any) code.add(new InsnNode(IOR));
            }
        }
    }
}
