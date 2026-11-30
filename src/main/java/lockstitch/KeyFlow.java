package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import lockstitch.IntegralConstants.Level;
import lockstitch.IntegralConstants.Source;
import org.objectweb.asm.tree.*;

/**
 * Control-flow key guard for one method body. Every basic block has its own key, which the key
 * local holds while the block runs. Each edge ends with a fix-up that maps the predecessor's key to the
 * successor's key, so a constant decoded in a block is correct only if the block was entered through
 * a legal edge. A block with several constants derives one more local from its key at its start and
 * decodes the constants from that. An exception handler cannot know where the throw happened, but the key
 * local still holds the key of the throwing block. Keys of the blocks that a handler protects share a
 * random bit field (and the other blocks do not), so the handler masks the live key and derives its own
 * key from the field value: a jump into the handler from any other block yields a wrong key.
 *
 * A body that cannot be split safely (JSR/RET, a jump target without a stack map frame, or a very
 * large body) is planned as one block, which is the plain single-key scheme.
 */
final class KeyFlow {
    private static final int SIZE_LIMIT = 40000;
    private static final int MAX_FIELDS = 10;
    private static final int SHARED_MIN_SITES = 3;

    private static final class Block {
        int key;
        boolean hasReal, hot;
        int sites;
        AbstractInsnNode first; // leader label
        Source derived;
    }

    private enum EdgeKind { FALL_AFTER, FALL_BEFORE, GOTO, JUMP, SWITCH }

    private record Edge(EdgeKind kind, Block from, Block to, AbstractInsnNode at) {}

    /** The handler checks {@code key & mask == value}. */
    private record Field(int mask, int value) {}

    private final MethodNode method;
    private final int bodyKey;
    private final Random rng;
    private final Set<? extends AbstractInsnNode> calls;
    private final boolean stub;
    private final Map<AbstractInsnNode, Block> blockOf = new IdentityHashMap<>();
    private final List<Block> blocks = new ArrayList<>();
    private final List<Edge> edges = new ArrayList<>();
    private final Map<LabelNode, Field> handlers = new LinkedHashMap<>();
    final boolean flat;
    /** The body is too large for anything but the cheapest decoders. */
    final boolean light;
    /** The local that holds the live key, and the one that holds a derived value in blocks that share one. */
    final int keySlot, derivedSlot;

    /**
     * {@code calls} are the instructions that get a decoded key argument. In a {@code stub} the literals
     * are decoded at the highest level and not shared.
     */
    KeyFlow(MethodNode method, int bodyKey, Random rng, Set<? extends AbstractInsnNode> calls, boolean stub) {
        this.method = method;
        this.bodyKey = bodyKey;
        this.rng = rng;
        this.calls = calls;
        this.stub = stub;
        int sites = 0, real = 0;
        boolean unsplittable = false;
        Set<LabelNode> handlerLabels = new HashSet<>();
        for (var t : method.tryCatchBlocks) handlerLabels.add(t.handler);
        for (var insn : method.instructions) {
            if (insn instanceof LabelNode l && handlerLabels.contains(l)) unsplittable |= entersByFlow(l);
            if (insn.getOpcode() < 0) continue;
            real++;
            if (insn instanceof JumpInsnNode j) {
                sites++;
                unsplittable |= j.getOpcode() == JSR || frameAfter(j.label) == null || handlerLabels.contains(j.label);
            } else if (insn instanceof TableSwitchInsnNode t) {
                sites += t.labels.size() + 1;
                for (var l : t.labels) unsplittable |= frameAfter(l) == null || handlerLabels.contains(l);
                unsplittable |= frameAfter(t.dflt) == null || handlerLabels.contains(t.dflt);
            } else if (insn instanceof LookupSwitchInsnNode t) {
                sites += t.labels.size() + 1;
                for (var l : t.labels) unsplittable |= frameAfter(l) == null || handlerLabels.contains(l);
                unsplittable |= frameAfter(t.dflt) == null || handlerLabels.contains(t.dflt);
            } else if (insn.getOpcode() == RET) {
                unsplittable = true;
            } else if (insn instanceof MethodInsnNode || IntegralConstants.isSite(insn)) {
                sites++;
            }
        }
        this.light = 3 * real + 90 * sites > SIZE_LIMIT;
        this.flat = unsplittable || light;
        this.keySlot = method.maxLocals;
        this.derivedSlot = keySlot + 1;
        if (!flat) split();
    }

    /** True if control can run into the handler label from the instruction before it. */
    private static boolean entersByFlow(LabelNode label) {
        var n = label.getPrevious();
        while (n != null && n.getOpcode() < 0) n = n.getPrevious();
        if (n == null) return true;
        int op = n.getOpcode();
        return !(op == GOTO || n instanceof TableSwitchInsnNode || n instanceof LookupSwitchInsnNode
                || (op >= IRETURN && op <= RETURN) || op == ATHROW);
    }

    Source source(AbstractInsnNode insn) {
        Block b = blockOf.get(insn);
        if (b == null) return new Source(keySlot, bodyKey);
        return b.derived != null ? b.derived : new Source(keySlot, b.key);
    }

    Level level(AbstractInsnNode insn) {
        if (light) return Level.CHEAP;
        if (stub && insn instanceof LdcInsnNode) return Level.FULL;
        Block b = blockOf.get(insn);
        return b != null && (b.hot || b.derived != null) ? Level.CHEAP : Level.MEDIUM;
    }

    boolean hot(AbstractInsnNode insn) {
        Block b = blockOf.get(insn);
        return b != null && b.hot;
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
        for (var t : method.tryCatchBlocks) leaders.add(t.handler);
        for (var insn : method.instructions) {
            if (insn instanceof JumpInsnNode j) leaders.add(j.label);
            else if (insn instanceof TableSwitchInsnNode t) { leaders.addAll(t.labels); leaders.add(t.dflt); }
            else if (insn instanceof LookupSwitchInsnNode t) { leaders.addAll(t.labels); leaders.add(t.dflt); }
        }

        Block cur = null;
        Block fallFrom = null;
        AbstractInsnNode fallAfter = null;
        for (var n : method.instructions.toArray()) {
            boolean real = n.getOpcode() >= 0;
            boolean leader = n instanceof LabelNode l && leaders.contains(l);
            if (!real && !leader) continue;
            if (cur == null || (leader && cur.hasReal)) {
                Block next = new Block();
                if (real) {
                    var label = new LabelNode();
                    method.instructions.insertBefore(n, label);
                    next.first = label;
                    blockOf.put(label, next);
                } else {
                    next.first = n;
                }
                blocks.add(next);
                if (cur != null) edges.add(new Edge(EdgeKind.FALL_BEFORE, cur, next, n));
                else if (fallFrom != null) edges.add(new Edge(EdgeKind.FALL_AFTER, fallFrom, next, fallAfter));
                cur = next;
                fallFrom = null;
            }
            blockOf.put(n, cur);
            if (!real) continue;
            cur.hasReal = true;
            if (IntegralConstants.isSite(n) || calls.contains(n)) cur.sites++;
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
        markLoops();
        assignKeys();
        if (!stub) {
            for (var b : blocks) {
                if (b.sites >= SHARED_MIN_SITES) b.derived = new Source(derivedSlot, rng.nextInt());
            }
        }
    }

    /** Blocks inside a backward jump's span run often; they get the cheap decoders. */
    private void markLoops() {
        Map<AbstractInsnNode, Integer> index = new IdentityHashMap<>();
        for (var n : method.instructions) index.put(n, index.size());
        for (var n : method.instructions) {
            if (!(n instanceof JumpInsnNode j) || index.get(j.label) > index.get(n)) continue;
            for (var m = (AbstractInsnNode) j.label; m != n; m = m.getNext()) {
                Block b = blockOf.get(m);
                if (b != null) b.hot = true;
            }
        }
    }

    private void assignKeys() {
        // The blocks each handler protects: those with an instruction inside one of its ranges.
        Map<LabelNode, Set<Block>> covered = new LinkedHashMap<>();
        for (var t : method.tryCatchBlocks) {
            var set = covered.computeIfAbsent(t.handler, h -> new LinkedHashSet<>());
            for (var n = (AbstractInsnNode) t.start; n != t.end; n = n.getNext()) {
                if (n.getOpcode() >= 0) set.add(blockOf.get(n));
            }
        }
        Map<Set<Block>, Field> fields = new LinkedHashMap<>();
        List<Integer> bits = new ArrayList<>();
        for (int i = 0; i < 32; i++) bits.add(i);
        Collections.shuffle(bits, rng);
        long distinct = covered.values().stream().distinct().count();
        int width = distinct == 0 ? 0 : Math.min(16, 32 / (int) Math.min(distinct, MAX_FIELDS));
        int used = 0;
        for (var e : covered.entrySet()) {
            Field f = fields.get(e.getValue());
            if (f == null) {
                int mask = 0;
                if (fields.size() < MAX_FIELDS) for (int i = 0; i < width; i++) mask |= 1 << bits.get(used++);
                f = new Field(mask, rng.nextInt() & mask);
                fields.put(e.getValue(), f);
            }
            handlers.put(e.getKey(), f);
        }
        for (var b : blocks) {
            int k = rng.nextInt();
            for (var e : fields.entrySet()) {
                int mask = e.getValue().mask(), value = e.getValue().value();
                if (e.getKey().contains(b)) k = (k & ~mask) | value;
                else if ((k & mask) == value && mask != 0) k ^= nthBit(mask, rng.nextInt(Integer.bitCount(mask)));
            }
            b.key = k;
        }
    }

    private static int nthBit(int mask, int n) {
        for (; n > 0; n--) mask &= mask - 1;
        return Integer.lowestOneBit(mask);
    }

    private Block target(LabelNode label) {
        return blockOf.get(label);
    }

    private static AbstractInsnNode firstReal(AbstractInsnNode label) {
        var n = label;
        while (n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    // ---- code generation -----------------------------------------------------------------

    /** Maps the value {@code from} in {@code slot} to {@code to}. Hot code gets only the short forms. */
    private InsnList fix(int from, int to, int slot, boolean hot) {
        InsnList code = new InsnList();
        switch (rng.nextInt(hot ? 3 : 5)) {
            case 0 -> {
                code.add(new VarInsnNode(ILOAD, slot));
                code.add(new LdcInsnNode(from ^ to));
                code.add(new InsnNode(IXOR));
            }
            case 1 -> {
                int m = rng.nextInt() | 1;
                code.add(new VarInsnNode(ILOAD, slot));
                code.add(new LdcInsnNode(m));
                code.add(new InsnNode(IMUL));
                code.add(new LdcInsnNode(to - m * from));
                code.add(new InsnNode(IADD));
            }
            case 2 -> {
                code.add(new VarInsnNode(ILOAD, slot));
                code.add(new LdcInsnNode(to - from));
                code.add(new InsnNode(IADD));
            }
            default -> IntegralConstants.decode(code, to, false, new Source(slot, from), rng,
                    light ? Level.CHEAP : Level.MEDIUM);
        }
        code.add(new VarInsnNode(ISTORE, slot));
        return code;
    }

    /**
     * Inserts key initialization, edge fix-ups, trampolines, shared-value derivations and handler key
     * derivations, and extends every frame with the key local.
     */
    void apply(int inputSlot, int seed, int tagBits, int delta) {
        extendFrames(keySlot);

        InsnList entry = new InsnList();
        if (inputSlot == -1) entry.add(new LdcInsnNode(seed));
        else entry.add(new VarInsnNode(ILOAD, inputSlot));
        if (tagBits != 0) {
            entry.add(new LdcInsnNode(tagBits));
            entry.add(new InsnNode(ISHL));
        }
        entry.add(new LdcInsnNode(delta));
        entry.add(new InsnNode(IADD));
        entry.add(new VarInsnNode(ISTORE, keySlot));
        if (!flat) entry.add(fix(bodyKey, blocks.get(0).key, keySlot, false));
        method.instructions.insert(entry);
        method.maxLocals = keySlot + 1;
        method.maxStack = Math.max(method.maxStack, 2);
        if (flat) return;

        for (var b : blocks) {
            if (b.derived == null) continue;
            InsnList code = new InsnList();
            int depth = IntegralConstants.decode(code, b.derived.value(), false, new Source(keySlot, b.key), rng,
                    b.hot ? Level.CHEAP : Level.FULL);
            code.add(new VarInsnNode(ISTORE, derivedSlot));
            method.instructions.insertBefore(firstReal(b.first), code);
            method.maxLocals = derivedSlot + 1;
            method.maxStack += depth;
        }

        List<AbstractInsnNode> trampolines = new ArrayList<>();
        for (var e : edges) {
            boolean hot = e.from().hot;
            switch (e.kind()) {
                case FALL_AFTER -> method.instructions.insert(e.at(), fix(e.from().key, e.to().key, keySlot, hot));
                case FALL_BEFORE -> method.instructions.insertBefore(e.at(), fix(e.from().key, e.to().key, keySlot, hot));
                case GOTO -> {
                    var j = (JumpInsnNode) e.at();
                    method.instructions.insertBefore(j, fix(e.from().key, target(j.label).key, keySlot, hot));
                }
                case JUMP -> {
                    var j = (JumpInsnNode) e.at();
                    j.label = trampoline(trampolines, j.label, e.from());
                }
                case SWITCH -> {
                    Map<LabelNode, LabelNode> done = new LinkedHashMap<>();
                    if (e.at() instanceof TableSwitchInsnNode t) {
                        t.dflt = done.computeIfAbsent(t.dflt, l -> trampoline(trampolines, l, e.from()));
                        t.labels.replaceAll(l -> done.computeIfAbsent(l, x -> trampoline(trampolines, x, e.from())));
                    } else if (e.at() instanceof LookupSwitchInsnNode t) {
                        t.dflt = done.computeIfAbsent(t.dflt, l -> trampoline(trampolines, l, e.from()));
                        t.labels.replaceAll(l -> done.computeIfAbsent(l, x -> trampoline(trampolines, x, e.from())));
                    }
                }
            }
        }
        for (var n : trampolines) method.instructions.add(n);

        handlers.forEach((label, field) -> {
            Block b = blockOf.get(label);
            InsnList code = new InsnList();
            code.add(new VarInsnNode(ILOAD, keySlot));
            code.add(new LdcInsnNode(field.mask()));
            code.add(new InsnNode(IAND));
            code.add(new VarInsnNode(ISTORE, keySlot));
            code.add(fix(field.value(), b.key, keySlot, b.hot));
            method.instructions.insertBefore(firstReal(label), code);
        });
    }

    private LabelNode trampoline(List<AbstractInsnNode> out, LabelNode target, Block from) {
        LabelNode label = new LabelNode();
        out.add(label);
        FrameNode frame = frameAfter(target);
        out.add(new FrameNode(F_NEW, frame.local.size(), frame.local.toArray(),
                frame.stack == null ? 0 : frame.stack.size(), frame.stack == null ? new Object[0] : frame.stack.toArray()));
        InsnList code = fix(from.key, target(target).key, keySlot, from.hot);
        for (var n : code) out.add(n);
        out.add(new JumpInsnNode(GOTO, target));
        return label;
    }

    private void extendFrames(int slot) {
        for (var insn : method.instructions) {
            if (!(insn instanceof FrameNode frame)) continue;
            if (frame.type != F_NEW) throw new IllegalArgumentException("Expected expanded stack map frames");
            List<Object> locals = frame.local == null ? new ArrayList<>() : new ArrayList<>(frame.local);
            int width = 0;
            for (Object local : locals) width += LONG.equals(local) || DOUBLE.equals(local) ? 2 : 1;
            if (width > slot) throw new IllegalArgumentException("Frame exceeds original maxLocals");
            for (; width < slot; width++) locals.add(TOP);
            locals.add(INTEGER);
            frame.local = locals;
        }
    }
}
