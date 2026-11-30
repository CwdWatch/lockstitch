package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.objectweb.asm.tree.*;

/**
 * Control-flow key guard for one method body. Every basic block has its own key, which the key
 * local holds while the block runs. Each edge ends with a fix-up that maps the predecessor's key to the
 * successor's key, so a constant decoded in a block is correct only if the block was entered through
 * a legal edge. Exception handlers cannot know where the throw happened, so they recompute their key
 * from a second, never-modified local that holds the body key.
 *
 * A body that cannot be split safely (JSR/RET, a jump target without a stack map frame, or a very
 * large body) is planned as one block, which is the plain single-key scheme.
 */
final class KeyFlow {
    private static final int SIZE_LIMIT = 40000;

    private static final class Block {
        int key;
        boolean hasReal;
        AbstractInsnNode first; // leader label or first real instruction
    }

    private enum EdgeKind { FALL_AFTER, FALL_BEFORE, GOTO, JUMP, SWITCH }

    private record Edge(EdgeKind kind, Block from, Block to, AbstractInsnNode at) {}

    private final MethodNode method;
    private final int bodyKey;
    private final Random rng;
    private final Map<AbstractInsnNode, Block> blockOf = new IdentityHashMap<>();
    private final List<Block> blocks = new ArrayList<>();
    private final List<Edge> edges = new ArrayList<>();
    private final List<AbstractInsnNode> handlerReset = new ArrayList<>();
    final boolean flat;
    /** Constants and call keys are encoded with the smaller decoders. */
    final boolean light;
    final boolean hasHandlers;
    /** Locals added by this guard: the base key (handlers only) and the live key. */
    final int baseSlot, keySlot;

    KeyFlow(MethodNode method, int bodyKey, Random rng) {
        this.method = method;
        this.bodyKey = bodyKey;
        this.rng = rng;
        int sites = 0, real = 0;
        boolean unsplittable = false;
        for (var insn : method.instructions) {
            if (insn.getOpcode() < 0) continue;
            real++;
            if (insn instanceof JumpInsnNode j) {
                sites++;
                unsplittable |= j.getOpcode() == JSR;
                unsplittable |= frameAfter(j.label) == null;
            } else if (insn instanceof TableSwitchInsnNode t) {
                sites += t.labels.size() + 1;
                for (var l : t.labels) unsplittable |= frameAfter(l) == null;
                unsplittable |= frameAfter(t.dflt) == null;
            } else if (insn instanceof LookupSwitchInsnNode t) {
                sites += t.labels.size() + 1;
                for (var l : t.labels) unsplittable |= frameAfter(l) == null;
                unsplittable |= frameAfter(t.dflt) == null;
            } else if (insn.getOpcode() == RET) {
                unsplittable = true;
            } else if (insn instanceof MethodInsnNode || insn instanceof LdcInsnNode || insn instanceof IntInsnNode
                    || insn instanceof IincInsnNode || (insn.getOpcode() >= ICONST_M1 && insn.getOpcode() <= ICONST_5)
                    || insn.getOpcode() == LCONST_0 || insn.getOpcode() == LCONST_1) {
                sites++;
            }
        }
        this.light = 3 * real + 90 * sites > SIZE_LIMIT;
        this.flat = unsplittable || light;
        this.hasHandlers = !flat && !method.tryCatchBlocks.isEmpty();
        this.baseSlot = method.maxLocals;
        this.keySlot = hasHandlers ? baseSlot + 1 : baseSlot;
        if (!flat) split();
    }

    int keyAt(AbstractInsnNode insn) {
        Block b = blockOf.get(insn);
        return b == null ? bodyKey : b.key;
    }

    private FrameNode frameAfter(LabelNode label) {
        for (var n = label.getNext(); n != null && n.getOpcode() < 0; n = n.getNext()) {
            if (n instanceof FrameNode f) return f;
        }
        return null;
    }

    private static boolean ends(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode
                || insn instanceof LookupSwitchInsnNode || (op >= IRETURN && op <= RETURN) || op == ATHROW;
    }

    private void split() {
        Set<LabelNode> leaders = new HashSet<>();
        Set<LabelNode> handlers = new HashSet<>();
        for (var t : method.tryCatchBlocks) {
            leaders.add(t.handler);
            handlers.add(t.handler);
        }
        for (var insn : method.instructions) {
            if (insn instanceof JumpInsnNode j) leaders.add(j.label);
            else if (insn instanceof TableSwitchInsnNode t) { leaders.addAll(t.labels); leaders.add(t.dflt); }
            else if (insn instanceof LookupSwitchInsnNode t) { leaders.addAll(t.labels); leaders.add(t.dflt); }
        }

        Block cur = null;
        Block fallFrom = null;
        AbstractInsnNode fallAfter = null;
        for (var n : method.instructions) {
            boolean real = n.getOpcode() >= 0;
            boolean leader = n instanceof LabelNode l && leaders.contains(l);
            if (!real && !leader) continue;
            if (cur == null || (leader && cur.hasReal)) {
                Block next = new Block();
                next.key = rng.nextInt();
                next.first = n;
                blocks.add(next);
                if (cur != null) edges.add(new Edge(EdgeKind.FALL_BEFORE, cur, next, n));
                else if (fallFrom != null) edges.add(new Edge(EdgeKind.FALL_AFTER, fallFrom, next, fallAfter));
                cur = next;
                fallFrom = null;
            }
            if (leader && handlers.contains(n)) handlerReset.add(n);
            blockOf.put(n, cur);
            if (!real) continue;
            cur.hasReal = true;
            if (!ends(n)) continue;
            if (n instanceof JumpInsnNode j) {
                // The target block may come later; apply() resolves it.
                edges.add(new Edge(j.getOpcode() == GOTO ? EdgeKind.GOTO : EdgeKind.JUMP, cur, null, n));
                if (j.getOpcode() != GOTO) {
                    fallFrom = cur;
                    fallAfter = n;
                }
            } else if (n instanceof TableSwitchInsnNode || n instanceof LookupSwitchInsnNode) {
                edges.add(new Edge(EdgeKind.SWITCH, cur, null, n));
            }
            cur = null;
        }
    }

    private Block target(LabelNode label) {
        return blockOf.get(label);
    }

    /** Returns the instruction that restores the key at a handler, after its label and frame. */
    private AbstractInsnNode firstReal(AbstractInsnNode label) {
        var n = label;
        while (n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    // ---- code generation -----------------------------------------------------------------

    private InsnList fix(int from, int to, int readSlot, int noiseSlot, int writeSlot) {
        InsnList code = new InsnList();
        switch (rng.nextInt(5)) {
            case 0 -> {
                code.add(new VarInsnNode(ILOAD, readSlot));
                code.add(new LdcInsnNode(from ^ to));
                code.add(new InsnNode(IXOR));
            }
            case 1 -> {
                int m = rng.nextInt() | 1;
                code.add(new VarInsnNode(ILOAD, readSlot));
                code.add(new LdcInsnNode(m));
                code.add(new InsnNode(IMUL));
                code.add(new LdcInsnNode(to - m * from));
                code.add(new InsnNode(IADD));
            }
            default -> IntegralConstants.decode(code, to, false, readSlot, from, noiseSlot, rng, false);
        }
        code.add(new VarInsnNode(ISTORE, writeSlot));
        return code;
    }

    /**
     * Inserts key initialization, edge fix-ups, trampolines and handler resets, and extends every
     * frame with the key locals. {@code baseSlot} is the first new local; the key local follows it
     * when handlers need a base local, and is the same slot otherwise.
     */
    void apply(int inputSlot, int seed, int tagBits, int delta) {
        extendFrames(baseSlot, hasHandlers);

        InsnList entry = new InsnList();
        if (inputSlot == -1) entry.add(new LdcInsnNode(seed));
        else entry.add(new VarInsnNode(ILOAD, inputSlot));
        if (tagBits != 0) {
            entry.add(new LdcInsnNode(tagBits));
            entry.add(new InsnNode(ISHL));
        }
        entry.add(new LdcInsnNode(delta));
        entry.add(new InsnNode(IADD));
        entry.add(new VarInsnNode(ISTORE, baseSlot));
        if (!flat) entry.add(fix(bodyKey, blocks.get(0).key, baseSlot, -1, keySlot));
        method.instructions.insert(entry);

        List<AbstractInsnNode> trampolines = new ArrayList<>();
        int noise = hasHandlers ? baseSlot : -1;
        for (var e : edges) {
            switch (e.kind()) {
                case FALL_AFTER -> method.instructions.insert(e.at(), fix(e.from().key, e.to().key, keySlot, noise, keySlot));
                case FALL_BEFORE -> method.instructions.insertBefore(e.at(), fix(e.from().key, e.to().key, keySlot, noise, keySlot));
                case GOTO -> {
                    var j = (JumpInsnNode) e.at();
                    method.instructions.insertBefore(j, fix(e.from().key, target(j.label).key, keySlot, noise, keySlot));
                }
                case JUMP -> {
                    var j = (JumpInsnNode) e.at();
                    j.label = trampoline(trampolines, j.label, e.from().key, keySlot, noise);
                }
                case SWITCH -> {
                    Map<LabelNode, LabelNode> done = new LinkedHashMap<>();
                    if (e.at() instanceof TableSwitchInsnNode t) {
                        t.dflt = done.computeIfAbsent(t.dflt, l -> trampoline(trampolines, l, e.from().key, keySlot, noise));
                        t.labels.replaceAll(l -> done.computeIfAbsent(l, x -> trampoline(trampolines, x, e.from().key, keySlot, noise)));
                    } else if (e.at() instanceof LookupSwitchInsnNode t) {
                        t.dflt = done.computeIfAbsent(t.dflt, l -> trampoline(trampolines, l, e.from().key, keySlot, noise));
                        t.labels.replaceAll(l -> done.computeIfAbsent(l, x -> trampoline(trampolines, x, e.from().key, keySlot, noise)));
                    }
                }
            }
        }
        for (var n : trampolines) method.instructions.add(n);

        for (var label : handlerReset) {
            method.instructions.insertBefore(firstReal(label), fix(bodyKey, blockOf.get(label).key, baseSlot, -1, keySlot));
        }
        method.maxLocals = keySlot + 1;
        method.maxStack = Math.max(method.maxStack, 2);
    }

    private LabelNode trampoline(List<AbstractInsnNode> out, LabelNode target, int fromKey, int keySlot, int noise) {
        LabelNode label = new LabelNode();
        out.add(label);
        FrameNode frame = frameAfter(target);
        out.add(new FrameNode(F_NEW, frame.local.size(), frame.local.toArray(),
                frame.stack == null ? 0 : frame.stack.size(), frame.stack == null ? new Object[0] : frame.stack.toArray()));
        InsnList code = fix(fromKey, target(target).key, keySlot, noise, keySlot);
        for (var n : code) out.add(n);
        out.add(new JumpInsnNode(GOTO, target));
        return label;
    }

    private void extendFrames(int slot, boolean base) {
        for (var insn : method.instructions) {
            if (!(insn instanceof FrameNode frame)) continue;
            if (frame.type != F_NEW) throw new IllegalArgumentException("Expected expanded stack map frames");
            List<Object> locals = frame.local == null ? new ArrayList<>() : new ArrayList<>(frame.local);
            int width = 0;
            for (Object local : locals) width += LONG.equals(local) || DOUBLE.equals(local) ? 2 : 1;
            if (width > slot) throw new IllegalArgumentException("Frame exceeds original maxLocals");
            for (; width < slot; width++) locals.add(TOP);
            locals.add(INTEGER);
            if (base) locals.add(INTEGER);
            frame.local = locals;
        }
    }
}
