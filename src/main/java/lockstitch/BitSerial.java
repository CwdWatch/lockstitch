package lockstitch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Rewrites int/long add, subtract, negate, and, or, xor into loops over the bit positions.
 * Consecutive operations of one expression (operands produced by plain loads and constants)
 * share a single loop with one carry or borrow local per operation.
 */
public final class BitSerial implements Opcodes {
    private BitSerial() {}

    private static final int ADD = 0, SUB = 1, NEG = 2, AND = 3, OR = 4, XOR = 5, MUL = 6, SHL = 7, SHR = 8, USHR = 9;

    private static final class State {
        final Object[] locals;
        final ArrayList<Object> stack;

        State(Object[] locals, ArrayList<Object> stack) {
            this.locals = locals;
            this.stack = stack;
        }

        State copy() {
            return new State(locals.clone(), new ArrayList<>(stack));
        }

        boolean hasUninitialized() {
            for (Object o : locals) if (uninit(o)) return true;
            for (Object o : stack) if (uninit(o)) return true;
            return false;
        }
    }

    /** Marks an object created by NEW and not yet initialized; methods holding one are left alone. */
    private static final Object NEW_MARK = new Object();

    private static boolean uninit(Object o) {
        return o instanceof LabelNode || o == NEW_MARK || o == UNINITIALIZED_THIS;
    }

    private static boolean wide(Object o) {
        return o == LONG || o == DOUBLE;
    }

    /** Both maps use JVM internal names. Methods that cannot be analysed are left unchanged. */
    public static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed) {
        return transform(classes, seed, Selection.ALL);
    }

    static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed, Selection selection) {
        var output = new LinkedHashMap<String, byte[]>();
        classes.forEach((name, bytes) -> {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
            if ((node.version & 0xFFFF) < V1_7) {
                output.put(name, bytes);
                return;
            }
            boolean changed = false;
            var originalMethods = new ArrayList<>(node.methods);
            var names = new HelperNames(originalMethods);
            for (var method : originalMethods) {
                if (!selection.allows(node.name, method, Pass.BITSERIAL)) continue;
                long mixed = ((long) seed << 32) ^ (node.name + '.' + method.name + method.desc).hashCode();
                changed |= rewrite(node, method, new SplittableRandom(mixed * 0x9E3779B97F4A7C15L), names);
            }
            if (!changed) {
                output.put(name, bytes);
                return;
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            output.put(name, writer.toByteArray());
        });
        return output;
    }

    /** Allocates pass-specific names without relying on descriptors being unique. */
    private static final class HelperNames {
        private final Set<String> used = new HashSet<>();
        private int next;

        HelperNames(List<MethodNode> methods) {
            for (var method : methods) used.add(method.name);
        }

        String allocate() {
            String name;
            do name = "$lockstitch$bits$" + next++; while (!used.add(name));
            return name;
        }
    }

    // ---- chain discovery -------------------------------------------------------------

    private static final class Node {
        final int kind; // -1 for a leaf
        final Node left, right;
        final int key; // leaves only: stack order, external operands negative
        int value; // constant push value, or the masked count of a lowered shift
        boolean constant, countOnly;
        int insn = -1;

        Node(int kind, Node left, Node right, int key) {
            this.kind = kind;
            this.left = left;
            this.right = right;
            this.key = key;
        }
    }

    private record Candidate(int end, Node root, int external, List<Node> leaves, List<Integer> dropped, int width) {}

    /** 1 for int, 2 for long, 0 otherwise. */
    private static int pushWidth(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op == ILOAD || (op >= ICONST_M1 && op <= ICONST_5) || op == BIPUSH || op == SIPUSH) return 1;
        if (op == LLOAD || op == LCONST_0 || op == LCONST_1) return 2;
        if (op == LDC) {
            Object c = ((LdcInsnNode) in).cst;
            return c instanceof Integer ? 1 : c instanceof Long ? 2 : 0;
        }
        return 0;
    }

    private static Integer constantOf(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op >= ICONST_M1 && op <= ICONST_5) return op - ICONST_0;
        if (op == BIPUSH || op == SIPUSH) return ((IntInsnNode) in).operand;
        if (op == LDC && ((LdcInsnNode) in).cst instanceof Integer i) return i;
        return null;
    }

    private static int opKind(int op) {
        return switch (op) {
            case IADD, LADD -> ADD;
            case ISUB, LSUB -> SUB;
            case INEG, LNEG -> NEG;
            case IAND, LAND -> AND;
            case IOR, LOR -> OR;
            case IXOR, LXOR -> XOR;
            case IMUL, LMUL -> MUL;
            case ISHL, LSHL -> SHL;
            case ISHR, LSHR -> SHR;
            case IUSHR, LUSHR -> USHR;
            default -> -1;
        };
    }

    private static int opWidth(int op) {
        return opKind(op) < 0 ? 0 : op % 2 == 0 ? 1 : 2; // the int opcodes of these families are even
    }

    private static List<Candidate> find(AbstractInsnNode[] code, int start, State at, Set<LabelNode> targets) {
        var cands = new ArrayList<Candidate>();
        var items = new ArrayList<Node>();
        var leaves = new ArrayList<Node>();
        var dropped = new ArrayList<Integer>();
        int width = 0, external = 0, pushes = 0;
        for (int j = start; j < code.length; j++) {
            var in = code[j];
            if (in instanceof LineNumberNode) continue;
            if (in instanceof LabelNode label) {
                if (targets.contains(label)) break;
                continue;
            }
            int w = pushWidth(in);
            if (w != 0) {
                Integer constant = constantOf(in);
                boolean count = width == 2 && w == 1; // long shifts take an int count
                if (!count) {
                    if (width != 0 && w != width) break;
                    width = w;
                }
                var leaf = new Node(-1, null, null, pushes++);
                leaf.insn = j;
                leaf.countOnly = count;
                if (constant != null) {
                    leaf.constant = true;
                    leaf.value = constant;
                }
                items.add(leaf);
                leaves.add(leaf);
                continue;
            }
            int kind = opKind(in.getOpcode());
            w = opWidth(in.getOpcode());
            if (kind < 0 || (width != 0 && w != width)) break;
            width = w;
            boolean shift = kind >= SHL;
            if (shift && width == 2 && !items.isEmpty() && !items.get(items.size() - 1).countOnly) break;
            int arity = kind == NEG ? 1 : 2;
            int needed = Math.max(0, arity - items.size());
            int depth = at.stack.size();
            boolean ok = external + needed <= depth;
            for (int k = 1; ok && k <= needed; k++) {
                Object expected = width == 1 ? INTEGER : LONG;
                if (shift && width == 2 && needed == 2 && k == 1) expected = INTEGER; // external long shift count
                ok = at.stack.get(depth - external - k) == expected;
            }
            if (!ok) break;
            var operands = new Node[2];
            for (int k = arity - 1; k >= 0; k--) {
                if (items.isEmpty()) {
                    var leaf = new Node(-1, null, null, -(++external));
                    leaf.countOnly = shift && width == 2 && k == 1;
                    leaves.add(leaf);
                    operands[k] = leaf;
                } else {
                    operands[k] = items.remove(items.size() - 1);
                }
            }
            if (shift) {
                var count = operands[1];
                if (operands[0].countOnly) break;
                if (count.kind < 0 && count.constant) {
                    leaves.removeIf(x -> x == count);
                    dropped.add(count.insn);
                }
            } else if ((operands[0] != null && operands[0].countOnly) || (operands[1] != null && operands[1].countOnly)) {
                break;
            }
            items.add(arity == 2 ? new Node(kind, operands[0], operands[1], 0) : new Node(kind, null, operands[0], 0));
            if (items.size() == 1) {
                cands.add(new Candidate(j, items.get(0), external, new ArrayList<>(leaves), new ArrayList<>(dropped), width));
            }
        }
        return cands;
    }

    // ---- stack and locals simulation ---------------------------------------------------

    private static Object frameType(Type t) {
        return switch (t.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> INTEGER;
            case Type.FLOAT -> FLOAT;
            case Type.LONG -> LONG;
            case Type.DOUBLE -> DOUBLE;
            case Type.ARRAY -> t.getDescriptor();
            default -> t.getInternalName();
        };
    }

    private static State initial(ClassNode owner, MethodNode m) {
        var locals = new Object[m.maxLocals];
        Arrays.fill(locals, TOP);
        int slot = 0;
        if ((m.access & ACC_STATIC) == 0) {
            locals[slot++] = m.name.equals("<init>") ? UNINITIALIZED_THIS : owner.name;
        }
        for (Type t : Type.getArgumentTypes(m.desc)) {
            locals[slot] = frameType(t);
            slot += t.getSize();
        }
        return new State(locals, new ArrayList<>());
    }

    private static State fromFrame(FrameNode f, int maxLocals) {
        var locals = new Object[maxLocals];
        Arrays.fill(locals, TOP);
        int slot = 0;
        if (f.local != null) {
            for (Object o : f.local) {
                locals[slot] = o;
                slot += wide(o) ? 2 : 1;
            }
        }
        return new State(locals, f.stack == null ? new ArrayList<>() : new ArrayList<>(f.stack));
    }

    private static Object ldcType(Object c) {
        if (c instanceof Integer) return INTEGER;
        if (c instanceof Float) return FLOAT;
        if (c instanceof Long) return LONG;
        if (c instanceof Double) return DOUBLE;
        if (c instanceof String) return "java/lang/String";
        if (c instanceof Type t) return t.getSort() == Type.METHOD ? "java/lang/invoke/MethodType" : "java/lang/Class";
        if (c instanceof Handle) return "java/lang/invoke/MethodHandle";
        return frameType(Type.getType(((ConstantDynamic) c).getDescriptor()));
    }

    private static Object pop(State s) {
        return s.stack.remove(s.stack.size() - 1);
    }

    private static void store(State s, int var, Object t) {
        if (var > 0 && wide(s.locals[var - 1])) s.locals[var - 1] = TOP;
        s.locals[var] = t;
        if (wide(t)) s.locals[var + 1] = TOP;
    }

    private static Object arrayType(String element) {
        return element.startsWith("[") ? "[" + element : "[L" + element + ";";
    }

    /** Applies one instruction. Returns false when control does not fall through or the effect is unknown. */
    private static boolean step(State s, AbstractInsnNode in, ClassNode owner) {
        int op = in.getOpcode();
        var st = s.stack;
        if (op < 0) return true;
        if (op >= IADD && op <= DREM) { // binary arithmetic
            pop(s);
            return true;
        }
        if (op >= INEG && op <= DNEG) return true;
        if (op >= ISHL && op <= LXOR) { // shifts and bitwise
            pop(s);
            return true;
        }
        if (op >= I2L && op <= I2S) {
            pop(s);
            st.add(new Object[]{LONG, FLOAT, DOUBLE, INTEGER, FLOAT, DOUBLE, INTEGER, LONG, DOUBLE, INTEGER, LONG,
                    FLOAT, INTEGER, INTEGER, INTEGER}[op - I2L]);
            return true;
        }
        switch (op) {
            case NOP, IINC -> {}
            case ACONST_NULL -> st.add(NULL);
            case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5, SIPUSH, BIPUSH, ILOAD -> st.add(INTEGER);
            case LCONST_0, LCONST_1, LLOAD -> st.add(LONG);
            case FCONST_0, FCONST_1, FCONST_2, FLOAD -> st.add(FLOAT);
            case DCONST_0, DCONST_1, DLOAD -> st.add(DOUBLE);
            case LDC -> st.add(ldcType(((LdcInsnNode) in).cst));
            case ALOAD -> {
                Object t = s.locals[((VarInsnNode) in).var];
                if (t == TOP || t == null) return false;
                st.add(t);
            }
            case IALOAD, BALOAD, CALOAD, SALOAD -> { pop(s); pop(s); st.add(INTEGER); }
            case LALOAD -> { pop(s); pop(s); st.add(LONG); }
            case FALOAD -> { pop(s); pop(s); st.add(FLOAT); }
            case DALOAD -> { pop(s); pop(s); st.add(DOUBLE); }
            case AALOAD -> {
                pop(s);
                Object a = pop(s);
                if (a == NULL) st.add(NULL);
                else if (a instanceof String d && d.startsWith("[")) {
                    String c = d.substring(1);
                    st.add(c.startsWith("L") ? c.substring(1, c.length() - 1) : c);
                } else return false;
            }
            case ISTORE, FSTORE, LSTORE, DSTORE, ASTORE -> store(s, ((VarInsnNode) in).var, pop(s));
            case IASTORE, LASTORE, FASTORE, DASTORE, AASTORE, BASTORE, CASTORE, SASTORE -> { pop(s); pop(s); pop(s); }
            case POP -> pop(s);
            case POP2 -> { if (!wide(pop(s))) pop(s); }
            case DUP -> { Object a = pop(s); st.add(a); st.add(a); }
            case DUP_X1 -> { Object a = pop(s), b = pop(s); st.add(a); st.add(b); st.add(a); }
            case DUP_X2 -> {
                Object a = pop(s), b = pop(s);
                if (wide(b)) { st.add(a); st.add(b); st.add(a); }
                else { Object c = pop(s); st.add(a); st.add(c); st.add(b); st.add(a); }
            }
            case DUP2 -> {
                Object a = pop(s);
                if (wide(a)) { st.add(a); st.add(a); }
                else { Object b = pop(s); st.add(b); st.add(a); st.add(b); st.add(a); }
            }
            case DUP2_X1 -> {
                Object a = pop(s);
                if (wide(a)) { Object b = pop(s); st.add(a); st.add(b); st.add(a); }
                else { Object b = pop(s), c = pop(s); st.add(b); st.add(a); st.add(c); st.add(b); st.add(a); }
            }
            case DUP2_X2 -> {
                Object a = pop(s);
                if (wide(a)) {
                    Object b = pop(s);
                    if (wide(b)) { st.add(a); st.add(b); st.add(a); }
                    else { Object c = pop(s); st.add(a); st.add(c); st.add(b); st.add(a); }
                } else {
                    Object b = pop(s), c = pop(s);
                    if (wide(c)) { st.add(b); st.add(a); st.add(c); st.add(b); st.add(a); }
                    else { Object d = pop(s); st.add(b); st.add(a); st.add(d); st.add(c); st.add(b); st.add(a); }
                }
            }
            case SWAP -> { Object a = pop(s), b = pop(s); st.add(a); st.add(b); }
            case LCMP, FCMPL, FCMPG, DCMPL, DCMPG -> { pop(s); pop(s); st.add(INTEGER); }
            case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IFNULL, IFNONNULL, PUTSTATIC, MONITORENTER, MONITOREXIT -> pop(s);
            case IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE, IF_ACMPEQ, IF_ACMPNE, PUTFIELD -> { pop(s); pop(s); }
            case GETSTATIC -> st.add(frameType(Type.getType(((FieldInsnNode) in).desc)));
            case GETFIELD -> { pop(s); st.add(frameType(Type.getType(((FieldInsnNode) in).desc))); }
            case INVOKEVIRTUAL, INVOKESPECIAL, INVOKESTATIC, INVOKEINTERFACE -> {
                var call = (MethodInsnNode) in;
                for (int i = Type.getArgumentTypes(call.desc).length; i > 0; i--) pop(s);
                if (op != INVOKESTATIC) {
                    Object recv = pop(s);
                    if (op == INVOKESPECIAL && call.name.equals("<init>")) {
                        Object init = recv == UNINITIALIZED_THIS ? owner.name : call.owner;
                        for (int i = 0; i < st.size(); i++) if (st.get(i) == recv) st.set(i, init);
                        for (int i = 0; i < s.locals.length; i++) if (s.locals[i] == recv) s.locals[i] = init;
                    }
                }
                Type r = Type.getReturnType(call.desc);
                if (r.getSort() != Type.VOID) st.add(frameType(r));
            }
            case INVOKEDYNAMIC -> {
                var call = (InvokeDynamicInsnNode) in;
                for (int i = Type.getArgumentTypes(call.desc).length; i > 0; i--) pop(s);
                Type r = Type.getReturnType(call.desc);
                if (r.getSort() != Type.VOID) st.add(frameType(r));
            }
            case NEW -> st.add(NEW_MARK);
            case NEWARRAY -> {
                pop(s);
                st.add(switch (((IntInsnNode) in).operand) {
                    case T_BOOLEAN -> "[Z"; case T_CHAR -> "[C"; case T_FLOAT -> "[F"; case T_DOUBLE -> "[D";
                    case T_BYTE -> "[B"; case T_SHORT -> "[S"; case T_INT -> "[I"; default -> "[J";
                });
            }
            case ANEWARRAY -> { pop(s); st.add(arrayType(((TypeInsnNode) in).desc)); }
            case ARRAYLENGTH, INSTANCEOF -> { pop(s); st.add(INTEGER); }
            case CHECKCAST -> { pop(s); st.add(((TypeInsnNode) in).desc); }
            case MULTIANEWARRAY -> {
                var m = (MultiANewArrayInsnNode) in;
                for (int i = 0; i < m.dims; i++) pop(s);
                st.add(m.desc);
            }
            default -> { return false; } // jumps, switches, returns, athrow, jsr, ret
        }
        return true;
    }

    // ---- rewriting ---------------------------------------------------------------------

    private static boolean rewrite(ClassNode owner, MethodNode m, SplittableRandom rng, HelperNames names) {
        if (m.instructions.size() == 0 || (m.access & (ACC_ABSTRACT | ACC_NATIVE)) != 0) return false;
        for (var in : m.instructions.toArray()) {
            if (in instanceof IincInsnNode inc) { // x += c is an addition too
                var list = new InsnList();
                list.add(new VarInsnNode(ILOAD, inc.var));
                list.add(inc.incr >= -1 && inc.incr <= 5 ? new InsnNode(ICONST_0 + inc.incr)
                        : inc.incr >= Byte.MIN_VALUE && inc.incr <= Byte.MAX_VALUE ? new IntInsnNode(BIPUSH, inc.incr)
                        : new IntInsnNode(SIPUSH, inc.incr));
                list.add(new InsnNode(IADD));
                list.add(new VarInsnNode(ISTORE, inc.var));
                m.instructions.insert(inc, list);
                m.instructions.remove(inc);
            }
        }
        var code = m.instructions.toArray();

        var targets = new HashSet<LabelNode>();
        for (var in : code) {
            if (in instanceof JumpInsnNode j) {
                if (j.getOpcode() == JSR) return false;
                targets.add(j.label);
            } else if (in instanceof TableSwitchInsnNode t) {
                targets.add(t.dflt);
                targets.addAll(t.labels);
            } else if (in instanceof LookupSwitchInsnNode l) {
                targets.add(l.dflt);
                targets.addAll(l.labels);
            } else if (in.getOpcode() == RET) {
                return false;
            } else if (in instanceof FrameNode f && f.type != F_NEW) {
                return false;
            }
        }
        for (var t : m.tryCatchBlocks) {
            targets.add(t.start);
            targets.add(t.end);
            targets.add(t.handler);
        }

        var before = new IdentityHashMap<AbstractInsnNode, State>();
        State cur = initial(owner, m);
        for (var in : code) {
            if (in instanceof FrameNode f) {
                cur = fromFrame(f, m.maxLocals);
            } else if (cur != null && in.getOpcode() >= 0) {
                before.put(in, cur.copy());
                if (!step(cur, in, owner)) cur = null;
            }
        }

        boolean changed = false;
        for (int i = 0; i < code.length; ) {
            var at = before.get(code[i]);
            if (at == null || at.hasUninitialized()
                    || (pushWidth(code[i]) == 0 && opKind(code[i].getOpcode()) < 0)) {
                i++;
                continue;
            }
            var cands = find(code, i, at, targets);
            int end = -1;
            for (int c = cands.size() - 1; c >= 0 && end < 0; c--) {
                if (helperize(owner, m, code, i, cands.get(c), rng, names)) end = cands.get(c).end();
            }
            if (end >= 0) changed = true;
            i = end < 0 ? i + 1 : end + 1;
        }
        return changed;
    }

    private static final int EXPR_STAGE = 0, MUL_STAGE = 1, SHIFT_STAGE = 2;

    /** One loop (or loop nest) that produces a whole word from words held in locals. */
    private static final class Stage {
        int type, kind, shift;
        Node root, a, b, result, count;
    }

    private static Node materialize(Node n, List<Stage> stages) {
        if (n.kind < 0) return n;
        var stage = new Stage();
        stage.type = EXPR_STAGE;
        stage.root = n;
        stage.result = new Node(-1, null, null, 0);
        stages.add(stage);
        return stage.result;
    }

    /**
     * Moves every operation that needs whole operands (multiply, right shifts) into its own stage.
     * The remaining tree only contains operations that work on a bit stream, least significant bit first.
     */
    private static Node lower(Node n, List<Stage> stages, int mask) {
        if (n.kind < 0) return n;
        switch (n.kind) {
            case MUL -> {
                var stage = new Stage();
                stage.type = MUL_STAGE;
                stage.a = materialize(lower(n.left, stages, mask), stages);
                stage.b = materialize(lower(n.right, stages, mask), stages);
                stage.result = new Node(-1, null, null, 0);
                stages.add(stage);
                return stage.result;
            }
            case SHL, SHR, USHR -> {
                boolean constant = n.right.kind < 0 && n.right.constant;
                if (n.kind == SHL && constant) {
                    var shl = new Node(SHL, lower(n.left, stages, mask), null, 0);
                    shl.value = n.right.value & mask;
                    return shl;
                }
                var stage = new Stage();
                stage.type = SHIFT_STAGE;
                stage.kind = n.kind;
                stage.a = materialize(lower(n.left, stages, mask), stages);
                if (constant) stage.shift = n.right.value & mask;
                else stage.count = materialize(lower(n.right, stages, mask), stages);
                stage.result = new Node(-1, null, null, 0);
                stages.add(stage);
                return stage.result;
            }
            default -> {
                var left = n.left == null ? null : lower(n.left, stages, mask);
                return new Node(n.kind, left, lower(n.right, stages, mask), 0);
            }
        }
    }

    /** Collects nodes that need a local: carries (add, subtract, negate) and shift-left word buffers. */
    private static void inlineNodes(Node n, List<Node> stateful, List<Node> shifts) {
        if (n.kind < 0) return;
        if (n.left != null) inlineNodes(n.left, stateful, shifts);
        if (n.right != null) inlineNodes(n.right, stateful, shifts);
        if (n.kind <= NEG) stateful.add(n);
        if (n.kind == SHL && n.value != 0) shifts.add(n);
    }

    private record Shape(int step, int from, int to, int mult, int offset) {}

    private static final class Builder {
        final InsnList out = new InsnList();
        final boolean isLong;
        final int bits;
        final SplittableRandom rng;
        final Map<Node, Integer> slot = new IdentityHashMap<>();
        Object[] headLocals, belowStack;
        int cnt, cnt2, pos, posO, tx, ty, tt, mcarry, addend;

        Builder(boolean isLong, SplittableRandom rng) {
            this.isLong = isLong;
            this.bits = isLong ? 64 : 32;
            this.rng = rng;
        }

        void insn(int op) { out.add(new InsnNode(op)); }
        void var(int op, int s) { out.add(new VarInsnNode(op, s)); }
        void iload(int s) { var(ILOAD, s); }
        void istore(int s) { var(ISTORE, s); }
        void wload(int s) { var(isLong ? LLOAD : ILOAD, s); }
        void wstore(int s) { var(isLong ? LSTORE : ISTORE, s); }
        void w(int intOp) { insn(isLong ? intOp + 1 : intOp); } // the long opcode follows the int one

        void ldc(int v) {
            if (v >= -1 && v <= 5) insn(ICONST_0 + v);
            else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) out.add(new IntInsnNode(BIPUSH, v));
            else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) out.add(new IntInsnNode(SIPUSH, v));
            else out.add(new LdcInsnNode(v));
        }

        FrameNode frame() {
            return new FrameNode(F_NEW, headLocals.length, headLocals, belowStack.length, belowStack);
        }

        /** Leaves bit {@code pos} (0 or 1) of the word local on the stack. */
        void bitOf(int word, int posSlot) {
            if (rng.nextBoolean()) {
                wload(word);
                ldc(bits - 1);
                iload(posSlot);
                insn(ISUB);
                w(ISHL);
                ldc(bits - 1);
                w(IUSHR);
                if (isLong) insn(L2I);
            } else {
                wload(word);
                iload(posSlot);
                w(IUSHR);
                if (isLong) insn(L2I);
                insn(ICONST_1);
                insn(IAND);
            }
        }

        /** Stack: bit. Sets bit {@code pos} of the word local, which must be clear (or combine with xor). */
        void deposit(int word, int posSlot, int combine) {
            if (isLong) insn(I2L);
            iload(posSlot);
            w(ISHL);
            wload(word);
            w(combine);
            wstore(word);
        }

        int combineOp() {
            return switch (rng.nextInt(3)) { case 0 -> IXOR; case 1 -> IOR; default -> IADD; };
        }

        Shape shape(boolean ordered) {
            int step = ordered || rng.nextBoolean() ? 1 : -1;
            int origin = bits * (rng.nextInt(2001) - 1000);
            int from = step == 1 ? origin : origin + bits - 1;
            int mult = ordered ? 1 : rng.nextInt(bits / 2) * 2 + 1;
            int offset = ordered ? 0 : rng.nextInt(bits);
            return new Shape(step, from, from + step * bits, mult, offset);
        }

        void position(Shape s, int counter, int target, boolean normalize) {
            iload(counter);
            if (s.mult() != 1) { ldc(s.mult()); insn(IMUL); }
            if (s.offset() != 0) { ldc(s.offset()); insn(IADD); }
            if (normalize) { ldc(bits - 1); insn(IAND); }
            istore(target);
        }

        /** The counter must already hold the start value. */
        void loop(int counter, int to, int step, Runnable body) {
            var head = new LabelNode();
            var exit = new LabelNode();
            boolean topTest = rng.nextBoolean();
            out.add(head);
            out.add(frame());
            if (topTest) {
                iload(counter);
                ldc(to);
                out.add(new JumpInsnNode(IF_ICMPEQ, exit));
            }
            body.run();
            iload(counter);
            ldc(step);
            insn(IADD);
            istore(counter);
            if (topTest) {
                out.add(new JumpInsnNode(GOTO, head));
                out.add(exit);
                out.add(frame());
            } else {
                iload(counter);
                ldc(to);
                out.add(new JumpInsnNode(IF_ICMPNE, head));
            }
        }

        /** Stack: x, y bits. Leaves the sum or difference bit; tx holds x afterwards. */
        void addBits(int carry, boolean subtract) {
            istore(ty);
            istore(tx);
            iload(tx); iload(ty); insn(IXOR); istore(tt);
            iload(tt); iload(carry); insn(IXOR);
            if (!subtract) {
                iload(tx); iload(ty); insn(IAND);
                iload(carry); iload(tt); insn(IAND);
            } else {
                iload(tx); insn(ICONST_1); insn(IXOR); iload(ty); insn(IAND);
                iload(tt); insn(ICONST_1); insn(IXOR); iload(carry); insn(IAND);
            }
            insn(IOR);
            istore(carry);
        }

        /** Evaluates the bit stream tree at the position in {@code pos}, leaving one bit on the stack. */
        void emit(Node n) {
            if (n.kind < 0) {
                bitOf(slot.get(n), pos);
                return;
            }
            if (n.left != null) emit(n.left);
            if (n.right != null) emit(n.right);
            switch (n.kind) {
                case AND -> insn(IAND);
                case OR -> insn(IOR);
                case XOR -> insn(IXOR);
                case NEG -> {
                    int c = slot.get(n);
                    istore(ty);
                    iload(ty); iload(c); insn(IXOR);
                    iload(ty); iload(c); insn(IOR); istore(c);
                }
                case ADD, SUB -> addBits(slot.get(n), n.kind == SUB);
                default -> { // SHL: bit i of the result is bit i - k of the operand, which is already known
                    if (n.value == 0) return;
                    int buffer = slot.get(n);
                    deposit(buffer, pos, IOR);
                    wload(buffer);
                    ldc(n.value);
                    w(ISHL);
                    iload(pos);
                    w(IUSHR);
                    if (isLong) insn(L2I);
                    insn(ICONST_1);
                    insn(IAND);
                }
            }
        }

        void expr(Stage st, boolean ordered) {
            var s = shape(ordered);
            int combine = combineOp();
            ldc(s.from());
            istore(cnt);
            loop(cnt, s.to(), s.step(), () -> {
                position(s, cnt, pos, false);
                emit(st.root);
                deposit(slot.get(st.result), pos, combine);
            });
        }

        /** Shift and add: for every multiplier bit, add (a << i) into the result with a serial adder. */
        void multiply(Stage st) {
            int a = slot.get(st.a), b = slot.get(st.b), x = slot.get(st.result);
            var s = shape(false);
            int originInner = bits * (rng.nextInt(2001) - 1000);
            ldc(s.from());
            istore(cnt);
            loop(cnt, s.to(), s.step(), () -> {
                position(s, cnt, posO, true);
                bitOf(b, posO);
                if (isLong) insn(I2L);
                w(INEG);
                wload(a);
                iload(posO);
                w(ISHL);
                w(IAND);
                wstore(addend);
                insn(ICONST_0);
                istore(mcarry);
                iload(posO);
                ldc(originInner);
                insn(IADD);
                istore(cnt2);
                loop(cnt2, originInner + bits, 1, () -> {
                    iload(cnt2);
                    istore(pos);
                    bitOf(x, pos);
                    bitOf(addend, pos);
                    addBits(mcarry, false);
                    iload(tx);
                    insn(IXOR); // sum bit xor operand bit: the flip to apply to the accumulator
                    deposit(x, pos, IXOR);
                });
            });
        }

        void shift(Stage st) {
            int a = slot.get(st.a), x = slot.get(st.result);
            var s = shape(false);
            ldc(s.from());
            istore(cnt);
            loop(cnt, s.to(), s.step(), () -> {
                position(s, cnt, pos, true);
                iload(pos);
                if (st.count == null) {
                    ldc(st.shift);
                } else {
                    iload(slot.get(st.count));
                    ldc(bits - 1);
                    insn(IAND);
                }
                insn(st.kind == SHL ? ISUB : IADD);
                istore(tt);
                if (st.kind == SHL) { // positions below zero read as zero
                    bitOf(a, tt);
                    insn(ICONST_1);
                    iload(tt); ldc(31); insn(IUSHR);
                    insn(IXOR);
                    insn(IAND);
                } else if (st.kind == SHR) { // clamp the source position to the sign bit
                    iload(tt);
                    ldc(bits - 1);
                    insn(ISUB);
                    istore(tx);
                    iload(tt);
                    iload(tx); iload(tx); ldc(31); insn(ISHR); insn(ICONST_M1); insn(IXOR); insn(IAND);
                    insn(ISUB);
                    istore(tt);
                    bitOf(a, tt);
                } else { // positions past the top read as zero
                    bitOf(a, tt);
                    iload(tt); ldc(bits); insn(ISUB); ldc(31); insn(IUSHR);
                    insn(IAND);
                }
                deposit(x, pos, IOR);
            });
        }
    }

    // The JVM permits 255 parameter slots, but keep headroom for future helper changes.
    private static final int HELPER_PARAMETER_SLOTS = 240;
    // A complete one-method probe class is larger than its Code attribute, so this is a conservative 60 KiB bound.
    private static final int HELPER_CLASSFILE_BYTES = 60_000;

    /** Builds a closed same-owner helper, then replaces the source operations with one call atomically. */
    private static boolean helperize(ClassNode owner, MethodNode caller, AbstractInsnNode[] code, int start,
            Candidate chain, SplittableRandom rng, HelperNames names) {
        boolean isLong = chain.width() == 2;
        var b = new Builder(isLong, rng);
        var leaves = new ArrayList<>(chain.leaves());
        leaves.sort((x, y) -> Integer.compare(x.key, y.key));

        var argumentTypes = new Type[leaves.size()];
        int parameterSlots = 0;
        for (int i = 0; i < leaves.size(); i++) {
            var leaf = leaves.get(i);
            Type type = leaf.countOnly ? Type.INT_TYPE : isLong ? Type.LONG_TYPE : Type.INT_TYPE;
            argumentTypes[i] = type;
            b.slot.put(leaf, parameterSlots);
            parameterSlots += type.getSize();
        }
        // A shorter candidate may still fit and becomes a semantic stage for the rest of the expression.
        if (parameterSlots > HELPER_PARAMETER_SLOTS) return false;

        String desc = Type.getMethodDescriptor(isLong ? Type.LONG_TYPE : Type.INT_TYPE, argumentTypes);
        var helper = new MethodNode(ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC, "$lockstitch$bits$probe", desc,
                null, null);
        var stages = new ArrayList<Stage>();
        Node out = materialize(lower(chain.root(), stages, b.bits - 1), stages);

        var stateful = new ArrayList<Node>();
        var shifts = new ArrayList<Node>();
        boolean multiplies = false;
        var ordered = new IdentityHashMap<Stage, Boolean>();
        for (var st : stages) {
            multiplies |= st.type == MUL_STAGE;
            if (st.type != EXPR_STAGE) continue;
            int before = stateful.size() + shifts.size();
            inlineNodes(st.root, stateful, shifts);
            ordered.put(st, stateful.size() + shifts.size() > before);
        }

        // Parameter slots hold the leaves. All generated loop state is private to the helper.
        record Var(Object id, int size, Object type) {}
        var vars = new ArrayList<Var>();
        Object wordType = isLong ? LONG : INTEGER;
        int wordSize = isLong ? 2 : 1;
        for (var st : stages) vars.add(new Var(st.result, wordSize, wordType));
        for (var n : stateful) vars.add(new Var(n, 1, INTEGER));
        for (var n : shifts) vars.add(new Var(n, wordSize, wordType));
        var counter = new Object[]{new Object(), new Object(), new Object()};
        vars.add(new Var(counter[0], 1, INTEGER));
        if (multiplies) {
            vars.add(new Var(counter[1], 1, INTEGER));
            vars.add(new Var(counter[2], 1, INTEGER));
        }
        var extra = new Object[]{new Object(), new Object(), new Object(), new Object(), new Object()};
        vars.add(new Var(extra[0], 1, null)); // pos
        vars.add(new Var(extra[1], 1, null)); // posO
        vars.add(new Var(extra[2], 1, null)); // tx
        vars.add(new Var(extra[3], 1, null)); // ty
        vars.add(new Var(extra[4], 1, null)); // tt
        var addendId = new Object();
        if (multiplies) vars.add(new Var(addendId, wordSize, wordType));
        for (int i = vars.size() - 1; i > 0; i--) java.util.Collections.swap(vars, i, rng.nextInt(i + 1));

        var frameLocals = new Object[parameterSlots + 2 * vars.size()];
        Arrays.fill(frameLocals, TOP);
        int parameter = 0;
        for (Type type : argumentTypes) {
            frameLocals[parameter] = type == Type.LONG_TYPE ? LONG : INTEGER;
            parameter += type.getSize();
        }
        var ids = new IdentityHashMap<Object, Integer>();
        int next = parameterSlots, last = parameterSlots;
        for (var v : vars) {
            ids.put(v.id(), next);
            frameLocals[next] = v.type() == null ? TOP : v.type();
            if (v.type() != null) last = next + v.size();
            next += v.size();
        }
        for (var v : vars) if (v.id() instanceof Node n) b.slot.put(n, ids.get(n));
        b.cnt = ids.get(counter[0]);
        if (multiplies) {
            b.cnt2 = ids.get(counter[1]);
            b.mcarry = ids.get(counter[2]);
            b.addend = ids.get(addendId);
        }
        b.pos = ids.get(extra[0]);
        b.posO = ids.get(extra[1]);
        b.tx = ids.get(extra[2]);
        b.ty = ids.get(extra[3]);
        b.tt = ids.get(extra[4]);

        var headLocals = new ArrayList<Object>();
        for (int s = 0; s < last; s++) {
            Object o = frameLocals[s];
            headLocals.add(o);
            if (wide(o)) s++;
        }
        b.headLocals = headLocals.toArray();
        b.belowStack = new Object[0];

        for (var v : vars) {
            if (v.type() == null) continue;
            int slot = ids.get(v.id());
            if (v.size() == 2) b.insn(LCONST_0); else b.insn(ICONST_0);
            b.var(v.size() == 2 ? LSTORE : ISTORE, slot);
        }
        for (var st : stages) {
            switch (st.type) {
                case EXPR_STAGE -> b.expr(st, ordered.get(st));
                case MUL_STAGE -> b.multiply(st);
                default -> b.shift(st);
            }
        }
        b.wload(b.slot.get(out));
        b.insn(isLong ? LRETURN : IRETURN);
        helper.instructions.add(b.out);
        helper.maxLocals = next;

        if (!fitsInHelper(owner.version, helper)) return false;
        helper.name = names.allocate();
        owner.methods.add(helper);
        caller.instructions.insertBefore(code[chain.end()],
                new MethodInsnNode(INVOKESTATIC, owner.name, helper.name, helper.desc, false));
        for (int j = start; j <= chain.end(); j++) {
            if (opKind(code[j].getOpcode()) >= 0) caller.instructions.remove(code[j]);
        }
        for (int j : chain.dropped()) caller.instructions.remove(code[j]);
        return true;
    }

    /** Rejects a site before touching its caller if the helper is near the Code limit. */
    private static boolean fitsInHelper(int version, MethodNode helper) {
        var probe = new ClassNode();
        probe.version = version;
        probe.access = ACC_FINAL;
        probe.name = "lockstitch/$BitSerial$Probe";
        probe.superName = "java/lang/Object";
        probe.methods.add(helper);
        try {
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            probe.accept(writer);
            return writer.toByteArray().length < HELPER_CLASSFILE_BYTES;
        } catch (org.objectweb.asm.MethodTooLargeException e) {
            return false;
        }
    }

}
