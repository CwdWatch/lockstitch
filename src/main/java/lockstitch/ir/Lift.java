package lockstitch.ir;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Lifts a straight-line run of int/long instructions that starts with an empty operand
 * stack into a bit graph. Input bit {@code 32 * w + i} is bit i of word w.
 */
public final class Lift {
    private Lift() {}

    /** A 32-bit input: an int local (part 0) or the low (1) / high (2) half of a long local. */
    public record Word(int slot, int part) {}

    /**
     * Values are bit vectors of width 32 or 64. {@code stack} lists the values left on the
     * operand stack, bottom first; {@code locals} the final values of every stored local.
     */
    public record Result(Graph graph, List<Word> words, List<int[]> stack, SortedMap<Integer, int[]> locals) {}

    public static final class Unsupported extends RuntimeException {
        Unsupported(String why) { super(why); }
    }

    public static Result lift(List<? extends AbstractInsnNode> insns, Random style, int maxNodes) {
        return new Lifter(style, maxNodes).run(insns);
    }

    private static final class Lifter {
        final Graph g;
        final int maxNodes;
        final List<Word> words = new ArrayList<>();
        final Map<Word, Integer> wordIndex = new HashMap<>();
        final ArrayDeque<int[]> stack = new ArrayDeque<>(); // top first
        final Map<Integer, int[]> locals = new HashMap<>();
        final Set<Integer> dirty = new HashSet<>();

        Lifter(Random style, int maxNodes) {
            this.g = new Graph(style);
            this.maxNodes = maxNodes;
        }

        int[] inputWord(Word w) {
            int index = wordIndex.computeIfAbsent(w, k -> { words.add(k); return words.size() - 1; });
            int[] bits = new int[32];
            for (int i = 0; i < 32; i++) bits[i] = g.input(index * 32 + i);
            return bits;
        }

        int[] load(int slot, boolean wide) {
            int[] known = locals.get(slot);
            if (known != null) {
                if ((known.length == 64) != wide) throw new Unsupported("local type change");
                return known;
            }
            int[] below = locals.get(slot - 1);
            if (below != null && below.length == 64) throw new Unsupported("half of a long");
            if (wide && locals.containsKey(slot + 1)) throw new Unsupported("overlapping locals");
            int[] bits;
            if (wide) {
                int[] lo = inputWord(new Word(slot, 1)), hi = inputWord(new Word(slot, 2));
                bits = new int[64];
                System.arraycopy(lo, 0, bits, 0, 32);
                System.arraycopy(hi, 0, bits, 32, 32);
            } else {
                bits = inputWord(new Word(slot, 0));
            }
            locals.put(slot, bits);
            return bits;
        }

        void store(int slot, int[] v) {
            int[] below = locals.get(slot - 1);
            if (below != null && below.length == 64) {
                locals.remove(slot - 1);
                dirty.remove(slot - 1);
            }
            if (v.length == 64) {
                locals.remove(slot + 1);
                dirty.remove(slot + 1);
            }
            locals.put(slot, v);
            dirty.add(slot);
        }

        int[] pop() {
            if (stack.isEmpty()) throw new Unsupported("stack underflow");
            return stack.pop();
        }

        void push(int[] v) { stack.push(v); }

        void binary(int op, boolean wide) {
            int[] y = pop(), x = pop();
            int[] r = switch (op) {
                case 0 -> Bits.add(g, x, y);
                case 1 -> Bits.sub(g, x, y);
                case 2 -> Bits.mul(g, x, y);
                case 3 -> Bits.and(g, x, y);
                case 4 -> Bits.or(g, x, y);
                default -> Bits.xor(g, x, y);
            };
            push(r);
        }

        void shift(Bits.Shift kind, boolean wide) {
            int[] amount = pop(), x = pop();
            push(Bits.shift(g, x, amount, kind));
        }

        Result run(List<? extends AbstractInsnNode> insns) {
            for (AbstractInsnNode insn : insns) {
                if (insn instanceof LineNumberNode) continue;
                int op = insn.getOpcode();
                if (op >= ICONST_M1 && op <= ICONST_5) push(Bits.constant(op - ICONST_0, 32));
                else if (op == LCONST_0 || op == LCONST_1) push(Bits.constant(op - LCONST_0, 64));
                else if (op == BIPUSH || op == SIPUSH) push(Bits.constant(((IntInsnNode) insn).operand, 32));
                else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i) push(Bits.constant(i, 32));
                else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long l) push(Bits.constant(l, 64));
                else if (op == ILOAD) push(load(((VarInsnNode) insn).var, false));
                else if (op == LLOAD) push(load(((VarInsnNode) insn).var, true));
                else if (op == ISTORE) store(((VarInsnNode) insn).var, wideCheck(pop(), false));
                else if (op == LSTORE) store(((VarInsnNode) insn).var, wideCheck(pop(), true));
                else if (insn instanceof IincInsnNode inc) {
                    store(inc.var, Bits.add(g, load(inc.var, false), Bits.constant(inc.incr, 32)));
                } else if (op == IADD || op == LADD) binary(0, op == LADD);
                else if (op == ISUB || op == LSUB) binary(1, op == LSUB);
                else if (op == IMUL || op == LMUL) binary(2, op == LMUL);
                else if (op == IAND || op == LAND) binary(3, op == LAND);
                else if (op == IOR || op == LOR) binary(4, op == LOR);
                else if (op == IXOR || op == LXOR) binary(5, op == LXOR);
                else if (op == ISHL || op == LSHL) shift(Bits.Shift.LEFT, op == LSHL);
                else if (op == ISHR || op == LSHR) shift(Bits.Shift.ARITHMETIC_RIGHT, op == LSHR);
                else if (op == IUSHR || op == LUSHR) shift(Bits.Shift.LOGICAL_RIGHT, op == LUSHR);
                else if (op == INEG || op == LNEG) push(Bits.neg(g, pop()));
                else if (op == I2L) push(Bits.resize(pop(), 64));
                else if (op == L2I) push(Bits.resize(pop(), 32));
                else if (op == I2B) push(Bits.narrow(pop(), 8, true));
                else if (op == I2S) push(Bits.narrow(pop(), 16, true));
                else if (op == I2C) push(Bits.narrow(pop(), 16, false));
                else if (op == POP) { if (pop().length != 32) throw new Unsupported("pop of long"); }
                else if (op == POP2) {
                    if (pop().length == 32) { if (pop().length != 32) throw new Unsupported("pop2"); }
                } else if (op == DUP) {
                    int[] v = pop();
                    if (v.length != 32) throw new Unsupported("dup of long");
                    push(v);
                    push(v);
                } else if (op == DUP2) {
                    int[] v = pop();
                    if (v.length == 64) { push(v); push(v); }
                    else { int[] u = pop(); push(u); push(v); push(u); push(v); }
                } else if (op == SWAP) {
                    int[] v = pop(), u = pop();
                    if (v.length != 32 || u.length != 32) throw new Unsupported("swap");
                    push(v);
                    push(u);
                } else throw new Unsupported("opcode " + op);
                if (g.size() > maxNodes) throw new Unsupported("graph too large");
            }
            List<int[]> out = new ArrayList<>(stack);
            java.util.Collections.reverse(out);
            SortedMap<Integer, int[]> stored = new TreeMap<>();
            for (int slot : dirty) stored.put(slot, locals.get(slot));
            return new Result(g, words, out, stored);
        }

        int[] wideCheck(int[] v, boolean wide) {
            if ((v.length == 64) != wide) throw new Unsupported("type mismatch");
            return v;
        }
    }
}
