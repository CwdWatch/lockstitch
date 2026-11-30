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

    private static final int ADD = 0, SUB = 1, NEG = 2, AND = 3, OR = 4, XOR = 5;

    /** Marks an object created by NEW and not yet initialized. */
    private static final class Uninit {}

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

    private static boolean uninit(Object o) {
        return o instanceof LabelNode || o instanceof Uninit || o == UNINITIALIZED_THIS;
    }

    private static boolean wide(Object o) {
        return o == LONG || o == DOUBLE;
    }

    /** Both maps use JVM internal names. Methods that cannot be analysed are left unchanged. */
    public static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed) {
        var output = new LinkedHashMap<String, byte[]>();
        classes.forEach((name, bytes) -> {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
            if ((node.version & 0xFFFF) < V1_7) {
                output.put(name, bytes);
                return;
            }
            boolean changed = false;
            for (var method : node.methods) {
                long mixed = ((long) seed << 32) ^ (node.name + '.' + method.name + method.desc).hashCode();
                changed |= rewrite(node, method, new SplittableRandom(mixed * 0x9E3779B97F4A7C15L));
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

    // ---- chain discovery -------------------------------------------------------------

    private static final class Node {
        final int kind; // -1 for a leaf
        final Node left, right;
        final int key; // leaves only: stack order, external operands negative

        Node(int kind, Node left, Node right, int key) {
            this.kind = kind;
            this.left = left;
            this.right = right;
            this.key = key;
        }
    }

    private record Candidate(int end, Node root, int external, List<Node> leaves, int width) {}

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

    private static int opKind(int op) {
        return switch (op) {
            case IADD, LADD -> ADD;
            case ISUB, LSUB -> SUB;
            case INEG, LNEG -> NEG;
            case IAND, LAND -> AND;
            case IOR, LOR -> OR;
            case IXOR, LXOR -> XOR;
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
                if (width != 0 && w != width) break;
                width = w;
                var leaf = new Node(-1, null, null, pushes++);
                items.add(leaf);
                leaves.add(leaf);
                continue;
            }
            int kind = opKind(in.getOpcode());
            w = opWidth(in.getOpcode());
            if (kind < 0 || (width != 0 && w != width)) break;
            width = w;
            int arity = kind == NEG ? 1 : 2;
            int needed = Math.max(0, arity - items.size());
            int depth = at.stack.size();
            boolean ok = external + needed <= depth;
            for (int k = 1; ok && k <= needed; k++) {
                ok = at.stack.get(depth - external - k) == (width == 1 ? INTEGER : LONG);
            }
            if (!ok) break;
            var operands = new Node[2];
            for (int k = arity - 1; k >= 0; k--) {
                if (items.isEmpty()) {
                    var leaf = new Node(-1, null, null, -(++external));
                    leaves.add(leaf);
                    operands[k] = leaf;
                } else {
                    operands[k] = items.remove(items.size() - 1);
                }
            }
            items.add(arity == 2 ? new Node(kind, operands[0], operands[1], 0) : new Node(kind, null, operands[0], 0));
            if (items.size() == 1) cands.add(new Candidate(j, items.get(0), external, new ArrayList<>(leaves), width));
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
            case NEW -> st.add(new Uninit());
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

    private static boolean rewrite(ClassNode owner, MethodNode m, SplittableRandom rng) {
        if (m.instructions.size() == 0 || (m.access & (ACC_ABSTRACT | ACC_NATIVE)) != 0) return false;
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

        int base = m.maxLocals, used = 0;
        for (int i = 0; i < code.length; ) {
            var at = before.get(code[i]);
            if (at == null || at.hasUninitialized()
                    || (pushWidth(code[i]) == 0 && opKind(code[i].getOpcode()) < 0)) {
                i++;
                continue;
            }
            var cands = find(code, i, at, targets);
            if (cands.isEmpty()) {
                i++;
                continue;
            }
            var chosen = rng.nextBoolean() ? cands.get(cands.size() - 1) : cands.get(rng.nextInt(cands.size()));
            int next = chosen.end() + 1;
            if (rng.nextInt(4) != 0) {
                used = Math.max(used, convert(m, code, i, chosen, at, base, rng));
                i = next;
            } else {
                i = next;
            }
        }
        if (used == 0) return false;
        m.maxLocals = base + used;
        return true;
    }

    private static final class Emitter {
        final InsnList out = new InsnList();
        final boolean isLong;
        final SplittableRandom rng;
        int pos, tx, ty, tt;
        int[] carry;
        int nextCarry;
        final Map<Node, Integer> leafSlot = new IdentityHashMap<>();
        final Map<Node, Integer> carrySlot = new IdentityHashMap<>();
        final Map<Node, Boolean> shiftLeft = new IdentityHashMap<>();

        Emitter(boolean isLong, SplittableRandom rng) {
            this.isLong = isLong;
            this.rng = rng;
        }

        void insn(int op) { out.add(new InsnNode(op)); }
        void var(int op, int slot) { out.add(new VarInsnNode(op, slot)); }
        void iload(int slot) { var(ILOAD, slot); }
        void istore(int slot) { var(ISTORE, slot); }

        void ldc(int v) {
            if (v >= -1 && v <= 5) insn(ICONST_0 + v);
            else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) out.add(new IntInsnNode(BIPUSH, v));
            else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) out.add(new IntInsnNode(SIPUSH, v));
            else out.add(new LdcInsnNode(v));
        }

        /** Leaves the bit (0 or 1) of the leaf at the current position on the stack. */
        void extract(Node leaf) {
            int bits = isLong ? 64 : 32;
            var slot = leafSlot.get(leaf);
            var(isLong ? LLOAD : ILOAD, slot);
            if (shiftLeft.get(leaf)) {
                ldc(bits - 1);
                iload(pos);
                insn(ISUB);
                insn(isLong ? LSHL : ISHL);
                ldc(bits - 1);
                insn(isLong ? LUSHR : IUSHR);
                if (isLong) insn(L2I);
            } else {
                iload(pos);
                insn(isLong ? LUSHR : IUSHR);
                if (isLong) insn(L2I);
                insn(ICONST_1);
                insn(IAND);
            }
        }

        void emit(Node n) {
            if (n.kind < 0) {
                extract(n);
                return;
            }
            if (n.left != null) emit(n.left);
            emit(n.right);
            switch (n.kind) {
                case AND -> insn(IAND);
                case OR -> insn(IOR);
                case XOR -> insn(IXOR);
                case NEG -> {
                    int c = carrySlot.get(n);
                    istore(ty);
                    iload(ty); iload(c); insn(IXOR);
                    iload(ty); iload(c); insn(IOR); istore(c);
                }
                default -> {
                    int c = carrySlot.get(n);
                    istore(ty);
                    istore(tx);
                    iload(tx); iload(ty); insn(IXOR); istore(tt);
                    iload(tt); iload(c); insn(IXOR);
                    if (n.kind == ADD) {
                        iload(tx); iload(ty); insn(IAND);
                        iload(c); iload(tt); insn(IAND);
                    } else {
                        iload(tx); insn(ICONST_1); insn(IXOR); iload(ty); insn(IAND);
                        iload(tt); insn(ICONST_1); insn(IXOR); iload(c); insn(IAND);
                    }
                    insn(IOR);
                    istore(c);
                }
            }
        }
    }

    private static void collect(Node n, List<Node> stateful) {
        if (n.kind < 0) return;
        if (n.left != null) collect(n.left, stateful);
        collect(n.right, stateful);
        if (n.kind <= NEG) stateful.add(n);
    }

    private static boolean carryFree(Node n) {
        var stateful = new ArrayList<Node>();
        collect(n, stateful);
        return stateful.isEmpty();
    }

    /** Replaces the operations in code[start..end] by a bit loop. Returns the number of locals used. */
    private static int convert(MethodNode m, AbstractInsnNode[] code, int start, Candidate chain, State at,
            int base, SplittableRandom rng) {
        boolean isLong = chain.width() == 2;
        int bits = isLong ? 64 : 32;
        var leaves = new ArrayList<>(chain.leaves());
        leaves.sort((a, b) -> Integer.compare(a.key, b.key));
        var stateful = new ArrayList<Node>();
        collect(chain.root(), stateful);
        boolean ordered = !stateful.isEmpty(); // carries need the least significant bit first

        // Local layout, shuffled. Slots of the temporaries stay unset in the loop header frame.
        record Var(Object id, int size, Object type) {}
        var vars = new ArrayList<Var>();
        for (var leaf : leaves) vars.add(new Var(leaf, isLong ? 2 : 1, isLong ? LONG : INTEGER));
        var result = new Object();
        var counter = new Object();
        var position = new Object();
        vars.add(new Var(result, isLong ? 2 : 1, isLong ? LONG : INTEGER));
        vars.add(new Var(counter, 1, INTEGER));
        vars.add(new Var(position, 1, null));
        for (var n : stateful) vars.add(new Var(n, 1, INTEGER));
        var tmpX = new Object();
        var tmpY = new Object();
        var tmpT = new Object();
        vars.add(new Var(tmpX, 1, null));
        vars.add(new Var(tmpY, 1, null));
        vars.add(new Var(tmpT, 1, null));
        for (int i = vars.size() - 1; i > 0; i--) java.util.Collections.swap(vars, i, rng.nextInt(i + 1));

        var e = new Emitter(isLong, rng);
        var frameLocals = new Object[at.locals.length + 2 * vars.size()];
        Arrays.fill(frameLocals, TOP);
        System.arraycopy(at.locals, 0, frameLocals, 0, at.locals.length);
        var slots = new IdentityHashMap<Object, Integer>();
        int slot = base, last = base;
        for (var v : vars) {
            slots.put(v.id(), slot);
            frameLocals[slot] = v.type() == null ? TOP : v.type();
            if (v.type() != null) last = slot + v.size();
            slot += v.size();
        }
        int total = slot - base;
        for (var leaf : leaves) {
            e.leafSlot.put(leaf, slots.get(leaf));
            e.shiftLeft.put(leaf, rng.nextBoolean());
        }
        for (var n : stateful) e.carrySlot.put(n, slots.get(n));
        e.pos = slots.get(position);
        e.tx = slots.get(tmpX);
        e.ty = slots.get(tmpY);
        e.tt = slots.get(tmpT);
        int cnt = slots.get(counter), res = slots.get(result);

        var headLocals = new ArrayList<Object>();
        for (int s = 0; s < last; s++) {
            Object o = frameLocals[s];
            headLocals.add(o);
            if (wide(o)) s++;
        }
        var belowStack = new ArrayList<>(at.stack.subList(0, at.stack.size() - chain.external()));

        // Counter: the position is cnt (carry chains) or an odd multiple of cnt plus an offset.
        int step = ordered || rng.nextBoolean() ? 1 : -1;
        int origin = bits * (rng.nextInt(2001) - 1000);
        int from = step == 1 ? origin : origin + bits - 1;
        int to = from + step * bits;
        int mult = ordered ? 1 : rng.nextInt(bits / 2) * 2 + 1;
        int offset = ordered ? 0 : rng.nextInt(bits);

        int n = leaves.size();
        var out = e.out;
        for (int k = n - 1; k >= 0; k--) e.var(isLong ? LSTORE : ISTORE, slots.get(leaves.get(k)));
        e.insn(isLong ? LCONST_0 : ICONST_0);
        e.var(isLong ? LSTORE : ISTORE, res);
        for (var c : stateful) {
            e.insn(ICONST_0);
            e.istore(slots.get(c));
        }
        e.ldc(from);
        e.istore(cnt);

        boolean topTest = rng.nextBoolean();
        var head = new LabelNode();
        var exit = new LabelNode();
        out.add(head);
        out.add(new FrameNode(F_NEW, headLocals.size(), headLocals.toArray(), belowStack.size(), belowStack.toArray()));
        if (topTest) {
            e.iload(cnt);
            e.ldc(to);
            out.add(new JumpInsnNode(IF_ICMPEQ, exit));
        }
        e.iload(cnt);
        if (mult != 1) {
            e.ldc(mult);
            e.insn(IMUL);
        }
        if (offset != 0) {
            e.ldc(offset);
            e.insn(IADD);
        }
        e.istore(e.pos);
        e.emit(chain.root());
        if (isLong) e.insn(I2L);
        e.iload(e.pos);
        e.insn(isLong ? LSHL : ISHL);
        e.var(isLong ? LLOAD : ILOAD, res);
        int[] combine = rng.nextInt(3) == 0 ? new int[]{IXOR, LXOR} : rng.nextBoolean() ? new int[]{IOR, LOR} : new int[]{IADD, LADD};
        e.insn(isLong ? combine[1] : combine[0]);
        e.var(isLong ? LSTORE : ISTORE, res);
        e.iload(cnt);
        e.ldc(step);
        e.insn(IADD);
        e.istore(cnt);
        if (topTest) {
            out.add(new JumpInsnNode(GOTO, head));
            out.add(exit);
            out.add(new FrameNode(F_NEW, headLocals.size(), headLocals.toArray(), belowStack.size(), belowStack.toArray()));
        } else {
            e.iload(cnt);
            e.ldc(to);
            out.add(new JumpInsnNode(IF_ICMPNE, head));
        }
        e.var(isLong ? LLOAD : ILOAD, res);

        m.instructions.insertBefore(code[chain.end()], out);
        for (int j = start; j <= chain.end(); j++) {
            if (opKind(code[j].getOpcode()) >= 0) m.instructions.remove(code[j]);
        }
        return total;
    }
}
